package com.shiver.cleanroomturbo.runtime.bytecode;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.shiver.cleanroomturbo.runtime.classloader.ArchiveResourceIndex;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

class FoundationCacheOptimizationTest implements Opcodes {
    @Test
    void publicQueriesRetainRawInputForLaterInspection(@TempDir Path dir) throws Exception {
        byte[] original = type("demo/Public", "java/lang/Object", false);
        Path jar = jar(dir.resolve("classes.jar"), Map.of("demo/Public.class", original));
        try (var loader = loader(jar)) {
            var index = ArchiveResourceIndex.forLoader(loader);
            try {
                var publicCache = new ConcurrentHashMap<String, byte[]>();
                byte[] publicBytes =
                        ArchiveResourceIndex.getClassBytesFromIndex(loader, "demo.Public", publicCache, null);
                assertArrayEquals(original, publicBytes);
                assertEquals(1, index.classCacheStats().reads());
                assertEquals(original.length, index.classCacheStats().retainedBytes());
                Arrays.fill(publicBytes, (byte) 0);
                assertSame(
                        publicBytes,
                        ArchiveResourceIndex.resolveForFindClass(
                                        loader, "demo/Public.class", "demo.Public", true, publicCache)
                                .bytes);
                byte[] raw = ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Public");
                assertArrayEquals(original, raw);
                assertEquals(1, index.classCacheStats().reads());
                assertEquals(original.length, index.classCacheStats().retainedBytes());
                Arrays.fill(raw, (byte) 0);
                assertArrayEquals(
                        original,
                        ArchiveResourceIndex.resolveForFindClass(loader, "demo/Public.class", "demo.Public", true, null)
                                .bytes);
                assertEquals(1, index.classCacheStats().reads());
            } finally {
                index.close();
            }
        }
    }

    @Test
    void directLoadUsesPublicCacheAndJarMissAllowsLaterJar(@TempDir Path dir) throws Exception {
        byte[] original = type("demo/Direct", "java/lang/Object", false);
        Path jar = jar(dir.resolve("classes.jar"), Map.of("demo/Direct.class", original));
        try (var loader = loader(jar)) {
            var index = ArchiveResourceIndex.forLoader(loader);
            try {
                var publicCache = new ConcurrentHashMap<String, byte[]>();
                var resolved = ArchiveResourceIndex.resolveForFindClass(
                        loader, "demo/Direct.class", "demo.Direct", true, publicCache);
                assertArrayEquals(original, resolved.bytes);
                assertSame(resolved.bytes, publicCache.get("demo.Direct"));
                assertEquals(0, index.classCacheStats().retainedBytes());
                Arrays.fill(resolved.bytes, (byte) 0);
                assertArrayEquals(original, ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Direct"));
                assertEquals(2, index.classCacheStats().reads());
                assertNull(ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Added"));
                assertNull(ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/OtherMissing"));
                Path added = jar(dir.resolve("added.jar"), Map.of("demo/Added.class", original));
                ArchiveResourceIndex.onAddUrl(loader, added.toUri().toURL());
                assertArrayEquals(original, ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Added"));
            } finally {
                index.close();
            }
        }
    }

    @Test
    void cachedPoolRechecksMappingSetsAndInPlaceMethodBodyChanges() {
        var writer = new ClassWriter(0);
        writer.visit(V1_8, ACC_PUBLIC, "demo/CachedPool", "La;", "java/lang/Object", null);
        var method = writer.visitMethod(ACC_PUBLIC, "body", "(Ljava/lang/Object;)V", null, null);
        method.visitCode();
        method.visitVarInsn(ALOAD, 1);
        method.visitInsn(POP);
        method.visitInsn(RETURN);
        method.visitMaxs(1, 2);
        method.visitEnd();
        writer.visitEnd();
        byte[] bytes = writer.toByteArray();
        var empty = ClassFileScanner.Utf8ByteSet.EMPTY;
        var a = ClassFileScanner.Utf8ByteSet.fromStrings(Set.of("a"));
        var b = ClassFileScanner.Utf8ByteSet.fromStrings(Set.of("b"));
        assertEquals("java/lang/Object", ClassFileScanner.readSuperAndInterfaces(bytes).superName);
        assertTrue(ClassFileScanner.canProveUnmapped(bytes, empty, empty));
        assertFalse(ClassFileScanner.canProveUnmapped(bytes.clone(), a, empty));
        assertTrue(ClassFileScanner.canProveUnmapped(bytes, empty, empty));
        replace(bytes, "La;", "Lb;");
        assertTrue(ClassFileScanner.canProveUnmapped(bytes, a, empty));
        assertFalse(ClassFileScanner.canProveUnmapped(bytes, b, empty));
        assertTrue(ClassFileScanner.canProveUnmapped(bytes, empty, empty));

        var reader = new ClassReader(bytes);
        var node = new ClassNode();
        reader.accept(node, 0);
        node.methods.get(0).maxStack = 0;
        var brokenWriter = new ClassWriter(reader, 0);
        node.accept(brokenWriter);
        byte[] broken = brokenWriter.toByteArray();
        int poolEnd = ClassFileScanner.findConstantPoolEnd(bytes);
        assertTrue(Arrays.equals(bytes, 0, poolEnd, broken, 0, poolEnd));
        assertEquals(bytes.length, broken.length);
        System.arraycopy(broken, 0, bytes, 0, bytes.length);
        assertFalse(ClassFileScanner.canProveUnmapped(bytes, empty, empty));
    }

    @Test
    void rawInspectionAndLoadingShareOneReadWithDetachedBytes(@TempDir Path dir) throws Exception {
        byte[] original = type("demo/Child", "java/lang/Object", true);
        Path jar = jar(dir.resolve("classes.jar"), Map.of("demo/Child.class", original));
        try (URLClassLoader loader = loader(jar)) {
            ArchiveResourceIndex index = ArchiveResourceIndex.forLoader(loader);
            try {
                byte[] raw = ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Child");
                assertArrayEquals(original, raw);
                Arrays.fill(raw, (byte) 0);
                var publicCache = new ConcurrentHashMap<String, byte[]>();
                assertArrayEquals(
                        original, ArchiveResourceIndex.getClassBytesFromIndex(loader, "demo.Child", publicCache, null));
                var resolved =
                        ArchiveResourceIndex.resolveForFindClass(loader, "demo/Child.class", "demo.Child", true, null);
                assertArrayEquals(original, resolved.bytes);
                Arrays.fill(resolved.bytes, (byte) 0);
                assertArrayEquals(original, ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Child"));
                assertEquals(1, index.classCacheStats().reads());
                assertEquals(1, index.classCacheStats().cachedClasses());
                assertTrue(index.classCacheStats().byteHits() >= 3);

                var first = ArchiveResourceIndex.getRawClassHeaderQuiet(loader, "demo/Child");
                first.interfaces[0] = "poisoned";
                var second = ArchiveResourceIndex.getRawClassHeaderQuiet(loader, "demo/Child");
                assertEquals("java/lang/Object", second.superName);
                assertArrayEquals(new String[] {"java/io/Serializable"}, second.interfaces);
                var again =
                        ArchiveResourceIndex.resolveForFindClass(loader, "demo/Child.class", "demo.Child", true, null);
                assertSame(resolved.codeSourceUrl, again.codeSourceUrl);
                assertEquals(1, index.classCacheStats().reads());
                assertEquals(1, index.classCacheStats().headerHits());
            } finally {
                index.close();
            }
        }
    }

    @Test
    void concurrentReadersInflateOnceAndOwnTheirArrays(@TempDir Path dir) throws Exception {
        byte[] original = type("demo/Concurrent", "java/lang/Object", false);
        Path jar = jar(dir.resolve("classes.jar"), Map.of("demo/Concurrent.class", original));
        try (URLClassLoader loader = loader(jar);
                var workers = Executors.newFixedThreadPool(8)) {
            var index = ArchiveResourceIndex.forLoader(loader);
            try {
                var start = new CountDownLatch(1);
                var reads = new ArrayList<Future<byte[]>>();
                for (int i = 0; i < 8; i++) {
                    reads.add(workers.submit(() -> {
                        assertTrue(start.await(10, TimeUnit.SECONDS));
                        return ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Concurrent");
                    }));
                }
                start.countDown();
                byte[] previous = null;
                for (var read : reads) {
                    byte[] result = read.get(10, TimeUnit.SECONDS);
                    assertArrayEquals(original, result);
                    assertNotSame(previous, result);
                    Arrays.fill(result, (byte) 0);
                    previous = result;
                }
                assertEquals(1, index.classCacheStats().reads());
                assertEquals(7, index.classCacheStats().byteHits());
            } finally {
                index.close();
            }
        }
    }

    @Test
    void directoriesStayLiveAndJarMissesDoNotHideAddedSources(@TempDir Path dir) throws Exception {
        Path classes = Files.createDirectories(dir.resolve("classes/demo"));
        byte[] original = type("demo/Live", "java/lang/Object", false);
        Path live = Files.write(classes.resolve("Live.class"), original);
        try (var loader =
                new URLClassLoader(new URL[] {dir.resolve("classes").toUri().toURL()}, null)) {
            ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
            var index = ArchiveResourceIndex.forLoader(loader);
            try {
                assertArrayEquals(original, ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Live"));
                byte[] changed = type("demo/Live", "java/lang/Number", false);
                Files.write(live, changed);
                assertArrayEquals(changed, ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Live"));
                assertEquals(
                        "java/lang/Number", ArchiveResourceIndex.getRawClassHeaderQuiet(loader, "demo/Live").superName);
                assertNull(ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Added"));
                Path added = jar(dir.resolve("added.jar"), Map.of("demo/Added.class", original));
                ArchiveResourceIndex.onAddUrl(loader, added.toUri().toURL());
                assertArrayEquals(original, ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Added"));
            } finally {
                index.close();
            }
        }
    }

    @Test
    void scanResultsNoticeSameArrayMutationAndConstantPoolGrowth() {
        byte[] bytes = type("demo/Scanned", "java/lang/Object", true);
        assertTrue(TransformerRuntimeHelper.containsSubscribeEvent(bytes));
        assertTrue(TransformerRuntimeHelper.containsOtherSideOnly(bytes, "CLIENT"));
        replace(bytes, "SubscribeEvent", "UnrelatedEvent");
        replace(bytes, "SERVER", "CLIENT");
        assertFalse(TransformerRuntimeHelper.containsSubscribeEvent(bytes));
        assertFalse(TransformerRuntimeHelper.containsOtherSideOnly(bytes, "CLIENT"));
        assertTrue(TransformerRuntimeHelper.containsOtherSideOnly(bytes, "SERVER"));
        replace(bytes, "UnrelatedEvent", "SubscribeEvent");
        assertTrue(TransformerRuntimeHelper.containsSubscribeEvent(bytes.clone()));
        assertEquals(0, TransformerRuntimeHelper.checkEventBytesFast(getClass().getClassLoader(), bytes));
        replace(bytes, "java/lang/Object", "demo/UnknownBase");
        assertEquals(-1, TransformerRuntimeHelper.checkEventBytesFast(null, bytes));
        assertTrue(TransformerRuntimeHelper.containsSubscribeEvent(
                type("demo/LongerConstantPoolName", "java/lang/Object", true)));
    }

    @Test
    void recursiveMappingChecksDoNotOverwriteOuterScanWorkspace() {
        var writer = new ClassWriter(0);
        writer.visit(V1_8, ACC_PUBLIC, "demo/OuterScan", null, "java/lang/Object", null);
        writer.visitMethod(ACC_PUBLIC | ACC_ABSTRACT, "mappedMember", "()V", null, null)
                .visitEnd();
        writer.visitEnd();
        byte[] outer = writer.toByteArray();
        var members = ClassFileScanner.Utf8ByteSet.fromStrings(Set.of("mappedMember"));
        var check = new ClassFileScanner.MemberOwnerMappingCheck() {
            @Override
            public boolean ownerHasMappings(String owner) {
                return false;
            }

            @Override
            public boolean classHasMappings(String name, String parent, String[] interfaces) {
                assertTrue(ClassFileScanner.canProveUnmapped(
                        type("demo/NestedScan", "java/lang/Number", true),
                        ClassFileScanner.Utf8ByteSet.EMPTY,
                        ClassFileScanner.Utf8ByteSet.EMPTY));
                assertEquals("demo/OuterScan", name);
                assertEquals("java/lang/Object", parent);
                return false;
            }
        };
        for (int i = 0; i < 20; i++) {
            assertTrue(
                    ClassFileScanner.canProveUnmapped(outer, ClassFileScanner.Utf8ByteSet.EMPTY, members, null, check));
            assertEquals("java/lang/Object", ClassFileScanner.readSuperAndInterfaces(outer).superName);
            assertTrue(ClassFileScanner.canProveUnmapped(
                    type("demo/Small", "java/lang/Object", false),
                    ClassFileScanner.Utf8ByteSet.EMPTY,
                    ClassFileScanner.Utf8ByteSet.EMPTY));
        }
        var unsafe = new ClassWriter(0);
        unsafe.visit(V1_8, ACC_PUBLIC, "demo/OuterScan", null, "java/lang/Object", null);
        var method = unsafe.visitMethod(ACC_PUBLIC, "mappedMember", "()V", null, null);
        method.visitCode();
        method.visitVarInsn(ALOAD, 0);
        method.visitMethodInsn(INVOKEVIRTUAL, "demo/MappedOwner", "mappedMember", "()V", false);
        method.visitInsn(RETURN);
        method.visitMaxs(1, 1);
        method.visitEnd();
        unsafe.visitEnd();
        var unsafeCheck = new ClassFileScanner.MemberOwnerMappingCheck() {
            @Override
            public boolean ownerHasMappings(String owner) {
                return "demo/MappedOwner".equals(owner);
            }

            @Override
            public boolean classHasMappings(String name, String parent, String[] interfaces) {
                return check.classHasMappings(name, parent, interfaces);
            }
        };
        assertFalse(ClassFileScanner.canProveUnmapped(
                unsafe.toByteArray(), ClassFileScanner.Utf8ByteSet.EMPTY, members, null, unsafeCheck));
    }

    @Test
    void signedRawCacheStillVerifiesAndRejectsTamperedEntry(@TempDir Path dir) throws Exception {
        byte[] original = type("demo/Signed", "java/lang/Object", false);
        Path signed = jar(dir.resolve("signed.jar"), Map.of("demo/Signed.class", original));
        jdkTool(
                dir,
                "keytool",
                "-genkeypair",
                "-keyalg",
                "EC",
                "-alias",
                "fixture",
                "-dname",
                "CN=Test",
                "-keystore",
                "test.p12",
                "-storepass",
                "changeit",
                "-validity",
                "2");
        jdkTool(dir, "jarsigner", "-keystore", "test.p12", "-storepass", "changeit", "signed.jar", "fixture");
        try (var loader = loader(signed)) {
            var index = ArchiveResourceIndex.forLoader(loader);
            try {
                var publicCache = new ConcurrentHashMap<String, byte[]>();
                byte[] publicBytes =
                        ArchiveResourceIndex.getClassBytesFromIndex(loader, "demo.Signed", publicCache, null);
                Arrays.fill(publicBytes, (byte) 0);
                var resolved = ArchiveResourceIndex.resolveForFindClass(
                        loader, "demo/Signed.class", "demo.Signed", true, publicCache);
                assertArrayEquals(original, resolved.bytes);
                assertNotNull(resolved.signers);
                assertTrue(resolved.signers.length > 0);
                assertEquals(2, index.classCacheStats().reads());
                assertEquals(original.length, index.classCacheStats().retainedBytes());
            } finally {
                index.close();
            }
        }
        try (var loader = loader(signed)) {
            var index = ArchiveResourceIndex.forLoader(loader);
            try {
                assertArrayEquals(original, ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Signed"));
                var resolved = ArchiveResourceIndex.resolveForFindClass(
                        loader, "demo/Signed.class", "demo.Signed", true, null);
                assertNotNull(resolved.signers);
                assertTrue(resolved.signers.length > 0);
                assertEquals(2, index.classCacheStats().reads());
                resolved.signers[0] = null;
                assertNotNull(
                        ArchiveResourceIndex.resolveForFindClass(loader, "demo/Signed.class", "demo.Signed", true, null)
                                .signers[0]);
                assertEquals(2, index.classCacheStats().reads());
            } finally {
                index.close();
            }
        }
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (var jar = new JarFile(signed.toFile(), false)) {
            for (JarEntry entry : Collections.list(jar.entries())) {
                try (var in = jar.getInputStream(entry)) {
                    entries.put(entry.getName(), in.readAllBytes());
                }
            }
        }
        entries.put("demo/Signed.class", type("demo/Tamper", "java/lang/Object", false));
        Path tampered = jar(dir.resolve("tampered.jar"), entries);
        try (var loader = loader(tampered)) {
            var index = ArchiveResourceIndex.forLoader(loader);
            try {
                assertNotNull(ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Signed"));
                assertThrows(
                        SecurityException.class,
                        () -> ArchiveResourceIndex.resolveForFindClass(
                                loader, "demo/Signed.class", "demo.Signed", true, null));
                assertThrows(
                        SecurityException.class,
                        () -> ArchiveResourceIndex.resolveForFindClass(
                                loader, "demo/Signed.class", "demo.Signed", false, null));
            } finally {
                index.close();
            }
        }
    }

    private static byte[] type(String name, String parent, boolean annotations) {
        var out = new ClassWriter(0);
        out.visit(
                V1_8,
                ACC_PUBLIC | ACC_ABSTRACT,
                name,
                null,
                parent,
                annotations ? new String[] {"java/io/Serializable"} : null);
        if (annotations) {
            out.visitAnnotation("Lnet/minecraftforge/fml/common/eventhandler/SubscribeEvent;", true)
                    .visitEnd();
            var side = out.visitAnnotation("Lnet/minecraftforge/fml/relauncher/SideOnly;", true);
            side.visitEnum("value", "Lnet/minecraftforge/fml/relauncher/Side;", "SERVER");
            side.visitEnd();
        }
        out.visitEnd();
        return out.toByteArray();
    }

    private static void replace(byte[] bytes, String before, String after) {
        byte[] target = before.getBytes(StandardCharsets.US_ASCII);
        byte[] replacement = after.getBytes(StandardCharsets.US_ASCII);
        assertEquals(target.length, replacement.length);
        for (int i = 0; i <= bytes.length - target.length; i++) {
            if (Arrays.equals(bytes, i, i + target.length, target, 0, target.length)) {
                System.arraycopy(replacement, 0, bytes, i, replacement.length);
                return;
            }
        }
        fail("没有找到待替换的常量 " + before);
    }

    private static URLClassLoader loader(Path jar) throws Exception {
        var loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null);
        ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
        return loader;
    }

    private static Path jar(Path path, Map<String, byte[]> entries) throws Exception {
        try (var out = new JarOutputStream(Files.newOutputStream(path))) {
            for (var entry : entries.entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return path;
    }

    private static void jdkTool(Path dir, String name, String... args) throws Exception {
        String exe = name + (System.getProperty("os.name").startsWith("Windows") ? ".exe" : "");
        var command = new ArrayList<>(
                List.of(Path.of(System.getProperty("java.home"), "bin", exe).toString()));
        Collections.addAll(command, args);
        Path diagnostic = dir.resolve(name + ".log");
        var process = new ProcessBuilder(command)
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(diagnostic.toFile())
                .start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), name + " 超时");
            assertEquals(0, process.exitValue(), new String(Files.readAllBytes(diagnostic), StandardCharsets.UTF_8));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
