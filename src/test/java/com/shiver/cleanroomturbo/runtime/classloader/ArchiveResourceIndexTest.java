package com.shiver.cleanroomturbo.runtime.classloader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.shiver.cleanroomturbo.patch.ClassPatcher;
import com.shiver.cleanroomturbo.patch.classloader.ActualClassLoaderPatcher;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

public class ArchiveResourceIndexTest implements Opcodes {

    @Test
    void concurrentLookupWaitsUntilIndexIsPublished(@TempDir Path dir) throws Exception {
        Path jar = writeJar(dir.resolve("race.jar"), Map.of(), Map.of("demo/Race.class", "present"));
        CountDownLatch indexing = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        URL pausedUrl = new URL(null, jar.toUri().toURL().toExternalForm(), new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL url) {
                throw new UnsupportedOperationException();
            }

            @Override
            protected String toExternalForm(URL url) {
                // 在 URL 转为 URI 时暂停，让第二个线程在索引尚未完成时查找。
                indexing.countDown();
                try {
                    if (!resume.await(10, TimeUnit.SECONDS)) {
                        throw new AssertionError("索引恢复超时");
                    }
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return super.toExternalForm(url);
            }
        });
        try (URLClassLoader loader = new URLClassLoader(new URL[] {pausedUrl});
                var workers = Executors.newFixedThreadPool(2)) {
            ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
            ArchiveResourceIndex index = ArchiveResourceIndex.forLoader(loader);
            var builder = workers.submit(() -> index.findResourceUrl("demo/Race.class"));
            try {
                assertTrue(indexing.await(10, TimeUnit.SECONDS));
                Map<String, byte[]> cache = new ConcurrentHashMap<>();
                Set<String> misses = ConcurrentHashMap.newKeySet();
                CountDownLatch lookupStarted = new CountDownLatch(1);
                var lookup = workers.submit(() -> {
                    lookupStarted.countDown();
                    return ArchiveResourceIndex.getClassBytesFromIndex(loader, "demo.Race", cache, misses);
                });
                assertTrue(lookupStarted.await(10, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> lookup.get(100, TimeUnit.MILLISECONDS));
                resume.countDown();
                assertNotNull(builder.get(10, TimeUnit.SECONDS));
                assertEquals("present", text(lookup.get(10, TimeUnit.SECONDS)));
                assertFalse(misses.contains("demo.Race"));
                assertEquals(
                        "present",
                        text(ArchiveResourceIndex.getClassBytesFromIndex(loader, "demo.Race", cache, misses)));
            } finally {
                resume.countDown();
                builder.get(10, TimeUnit.SECONDS);
                index.close();
            }
        }
    }

    @Test
    void concurrentLoadersAlwaysReceiveTheirOwnIndex() throws Exception {
        try (URLClassLoader first = new URLClassLoader(new URL[0]);
                URLClassLoader second = new URLClassLoader(new URL[0]);
                var workers = Executors.newFixedThreadPool(2)) {
            ArchiveResourceIndex firstIndex = ArchiveResourceIndex.forLoader(first);
            ArchiveResourceIndex secondIndex = ArchiveResourceIndex.forLoader(second);
            CountDownLatch start = new CountDownLatch(1);
            try {
                var firstLookups = workers.submit(() -> checkLoaderCache(first, firstIndex, start));
                var secondLookups = workers.submit(() -> checkLoaderCache(second, secondIndex, start));
                start.countDown();
                firstLookups.get(10, TimeUnit.SECONDS);
                secondLookups.get(10, TimeUnit.SECONDS);
            } finally {
                start.countDown();
                firstIndex.close();
                secondIndex.close();
            }
        }
    }

    @Test
    void multiReleaseUrlsReadTheSameEntryAsClassBytes(@TempDir Path dir) throws Exception {
        Path jar = writeJar(
                dir.resolve("multi release#1.jar"),
                Map.of("Multi-Release", "true"),
                Map.of(
                        "demo/Mr.class", "base",
                        "META-INF/versions/21/demo/Mr.class", "java21",
                        "META-INF/versions/21/demo/Only.class", "only21"));
        try (URLClassLoader loader = newPatchedLoader(jar.toUri().toURL())) {
            ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
            try {
                for (String name : List.of("Mr", "Only")) {
                    String path = "demo/" + name + ".class";
                    String expected = name.equals("Mr") ? "java21" : "only21";
                    assertEquals(expected, text(readUrl(loader.findResource(path))));
                    assertEquals(expected, text(readUrl(ArchiveResourceIndex.findResource(loader, path))));
                    List<URL> urls = Collections.list(loader.findResources(path));
                    assertEquals(1, urls.size());
                    assertEquals(expected, text(readUrl(urls.getFirst())));
                    assertEquals(
                            expected,
                            text(ArchiveResourceIndex.getClassBytesFromIndex(loader, "demo." + name, null, null)));
                    var resolved = ArchiveResourceIndex.resolveForFindClass(loader, path, "demo." + name, true, null);
                    assertNotNull(resolved);
                    assertEquals(expected, text(resolved.bytes));
                    assertEquals("jar", resolved.codeSourceUrl.getProtocol());
                    assertEquals(resolved.jarFileUrl.toExternalForm() + "!/", resolved.codeSourceUrl.getPath());
                }
            } finally {
                closeIndex(loader);
            }
        }
    }

    @Test
    void manifestDependenciesKeepNativeLookupOrderAndStayIndexed(@TempDir Path dir) throws Exception {
        writeJar(
                dir.resolve("dependency.jar"),
                Map.of(),
                Map.of("dependency/Only.class", "dependency-only", "demo/Shared.class", "dependency-first"));
        Path root = writeJar(
                dir.resolve("root.jar"), Map.of("Class-Path", "dependency.jar"), Map.of("root/Main.class", "root"));
        Path later = writeJar(dir.resolve("later.jar"), Map.of(), Map.of("demo/Shared.class", "later"));
        URL[] urls = {root.toUri().toURL(), later.toUri().toURL()};
        try (URLClassLoader loader = newPatchedLoader(urls);
                URLClassLoader standard = new URLClassLoader(urls)) {
            ArchiveResourceIndex.registerInitialUrls(loader, urls);
            try {
                ArchiveResourceIndex index = ArchiveResourceIndex.forLoader(loader);
                assertFalse(index.hasFallbackUrls());
                Set<String> misses = ConcurrentHashMap.newKeySet();
                assertEquals(
                        "dependency-only",
                        text(ArchiveResourceIndex.getClassBytesFromIndex(loader, "dependency.Only", null, misses)));
                // 依赖排在显式添加的 later.jar 前，索引直接按 URLClassLoader DFS 顺序命中 dependency-first。
                assertEquals(
                        "dependency-first",
                        text(ArchiveResourceIndex.getClassBytesFromIndex(loader, "demo.Shared", null, misses)));
                var resolved = ArchiveResourceIndex.resolveForFindClass(
                        loader, "demo/Shared.class", "demo.Shared", true, null);
                assertNotNull(resolved);
                assertEquals("dependency-first", text(resolved.bytes));
                assertEquals("dependency-first", text(getPatchedClassBytes(loader, "demo.Shared")));
                assertEquals("dependency-only", text(getPatchedClassBytes(loader, "dependency.Only")));
                assertEquals(
                        externalForms(Collections.list(standard.findResources("demo/Shared.class"))),
                        externalForms(Collections.list(loader.findResources("demo/Shared.class"))));
                assertNull(ArchiveResourceIndex.getClassBytesFromIndex(loader, "demo.Missing", null, misses));
                assertTrue(misses.contains("demo.Missing"));
                assertFalse(misses.contains("dependency.Only"));
            } finally {
                closeIndex(loader);
            }
        }
    }

    @Test
    void manifestMissingAndCyclicDependenciesStayIndexed(@TempDir Path dir) throws Exception {
        Path a = dir.resolve("a.jar");
        Path b = dir.resolve("b.jar");
        writeJar(a, Map.of("Class-Path", "does-not-exist/dep.jar b.jar"), Map.of("p/A.class", "classA"));
        writeJar(b, Map.of("Class-Path", "a.jar"), Map.of("p/B.class", "classB"));
        URL[] urls = {a.toUri().toURL()};
        try (URLClassLoader loader = newPatchedLoader(urls)) {
            ArchiveResourceIndex.registerInitialUrls(loader, urls);
            try {
                ArchiveResourceIndex index = ArchiveResourceIndex.forLoader(loader);
                assertFalse(index.hasFallbackUrls());
                assertEquals("classA", text(ArchiveResourceIndex.getClassBytesFromIndex(loader, "p.A", null, null)));
                assertEquals("classB", text(ArchiveResourceIndex.getClassBytesFromIndex(loader, "p.B", null, null)));
            } finally {
                closeIndex(loader);
            }
        }
    }

    @Test
    void partialFallbackKeepsEarlierEntriesFastWithoutBrokenOrder(@TempDir Path dir) throws Exception {
        Path first = writeJar(dir.resolve("first.jar"), Map.of(), Map.of("before/Hit.class", "before-hit"));
        Path broken = dir.resolve("broken.jar");
        Files.writeString(broken, "not a zip");
        Map<String, byte[]> dynamicEntries = new ConcurrentHashMap<>();
        dynamicEntries.put("demo/Shadowed.class", "from-fallback".getBytes(StandardCharsets.UTF_8));
        URL asmgenStyle = new URL("asmtest", null, -1, "/", new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL url) {
                String path = url.getFile();
                if (path != null && path.startsWith("/")) {
                    path = path.substring(1);
                }
                byte[] payload = path == null ? null : dynamicEntries.get(path);
                if (payload == null) {
                    return null;
                }
                return new URLConnection(url) {
                    @Override
                    public void connect() {}

                    @Override
                    public InputStream getInputStream() {
                        return new ByteArrayInputStream(payload);
                    }
                };
            }
        });
        Path zenStyleTarget = writeJar(dir.resolve("zen-target.jar"), Map.of(), Map.of("p/Marker.class", "marker"));
        URL jarEntryFallback = new URL("jar:" + zenStyleTarget.toUri().toURL() + "!/p/Marker.class");
        Path last = writeJar(
                dir.resolve("last.jar"),
                Map.of(),
                Map.of(
                        "after/Hit.class", "after-hit",
                        "demo/Shadowed.class", "from-last-jar"));
        URL[] urls = {
            first.toUri().toURL(),
            broken.toUri().toURL(),
            asmgenStyle,
            jarEntryFallback,
            last.toUri().toURL()
        };
        try (URLClassLoader loader = newPatchedLoader(urls)) {
            ArchiveResourceIndex.registerInitialUrls(loader, urls);
            try {
                ArchiveResourceIndex index = ArchiveResourceIndex.forLoader(loader);
                assertTrue(index.hasFallbackUrls());
                Set<String> misses = ConcurrentHashMap.newKeySet();
                // 位于 fallback 之前的 JAR 直接命中 O(1) 索引。
                assertEquals(
                        "before-hit",
                        text(ArchiveResourceIndex.getClassBytesFromIndex(loader, "before.Hit", null, misses)));
                assertNotNull(ArchiveResourceIndex.resolveForFindClass(
                        loader, "before/Hit.class", "before.Hit", false, null));
                assertNotNull(ArchiveResourceIndex.findResource(loader, "before/Hit.class"));
                assertTrue(ArchiveResourceIndex.shouldBypassParent(loader, "before.Hit"));
                // 逐个探测 fallback 后未命中的类，排在 asmgen:/ 等之后的 mod JAR 依然走 O(1) 索引！
                assertEquals(
                        "after-hit",
                        text(ArchiveResourceIndex.getClassBytesFromIndex(loader, "after.Hit", null, misses)));
                assertNotNull(
                        ArchiveResourceIndex.resolveForFindClass(loader, "after/Hit.class", "after.Hit", false, null));
                assertEquals("after-hit", text(ArchiveResourceIndex.getRawClassBytesQuiet(loader, "after/Hit")));
                assertTrue(ArchiveResourceIndex.shouldBypassParent(loader, "after.Hit"));
                // 若前面的 fallback URL 真正命中同名资源，索引主动让位给 fallback（绝不被后面 JAR 覆盖）。
                assertEquals(
                        "from-fallback",
                        text(readUrl(ArchiveResourceIndex.findResource(loader, "demo/Shadowed.class"))));
                assertNull(ArchiveResourceIndex.getClassBytesFromIndex(loader, "demo.Shadowed", null, misses));
                assertNull(ArchiveResourceIndex.resolveForFindClass(
                        loader, "demo/Shadowed.class", "demo.Shadowed", false, null));
                assertEquals("from-fallback", text(getPatchedClassBytes(loader, "demo.Shadowed")));
                // 存在动态 fallback 时缺失查询不写入 negativeResourceCache，动态注册后仍可加载。
                assertNull(getPatchedClassBytes(loader, "wrapper.Dynamic"));
                assertFalse(misses.contains("wrapper.Dynamic"));
                dynamicEntries.put("wrapper/Dynamic.class", "generated".getBytes(StandardCharsets.UTF_8));
                assertEquals("generated", text(getPatchedClassBytes(loader, "wrapper.Dynamic")));
            } finally {
                closeIndex(loader);
            }
        }
    }

    @Test
    void fallbackEnumerationMatchesNativeResultsWithoutDuplicates(@TempDir Path dir) throws Exception {
        Path first = writeJar(dir.resolve("first.jar"), Map.of(), Map.of("services/test.txt", "first"));
        Path broken = dir.resolve("broken.jar");
        Files.writeString(broken, "not a zip");
        Path last = writeJar(dir.resolve("last.jar"), Map.of(), Map.of("services/test.txt", "last"));
        URL[] urls = {
            first.toUri().toURL(), broken.toUri().toURL(), last.toUri().toURL()
        };
        try (URLClassLoader loader = newPatchedLoader(urls);
                URLClassLoader standard = new URLClassLoader(urls)) {
            ArchiveResourceIndex.registerInitialUrls(loader, urls);
            try {
                assertTrue(ArchiveResourceIndex.forLoader(loader).hasFallbackUrls());
                List<URL> actual = Collections.list(loader.findResources("services/test.txt"));
                assertEquals(
                        externalForms(Collections.list(standard.findResources("services/test.txt"))),
                        externalForms(actual));
                assertEquals(2, actual.size());
                assertEquals("first", text(readUrl(actual.getFirst())));
                assertEquals("last", text(readUrl(actual.getLast())));
            } finally {
                closeIndex(loader);
            }
        }
    }

    @Test
    void manifestDirectoryEntriesRequireTrailingSlash(@TempDir Path dir) throws Exception {
        Path classesDir = dir.resolve("classes");
        Files.createDirectories(classesDir.resolve("demo"));
        Files.writeString(classesDir.resolve("demo/Only.class"), "from-directory");
        Path withoutSlash = writeJar(dir.resolve("without-slash.jar"), Map.of("Class-Path", "classes"), Map.of());
        Path mixedSlash = writeJar(dir.resolve("mixed-slash.jar"), Map.of("Class-Path", "classes classes/"), Map.of());

        try (URLClassLoader loader = newPatchedLoader(withoutSlash.toUri().toURL());
                URLClassLoader standard =
                        new URLClassLoader(new URL[] {withoutSlash.toUri().toURL()})) {
            ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
            try {
                assertNull(standard.findResource("demo/Only.class"));
                assertNull(ArchiveResourceIndex.findResource(loader, "demo/Only.class"));
                assertNull(ArchiveResourceIndex.getClassBytesFromIndex(loader, "demo.Only", null, null));
            } finally {
                closeIndex(loader);
            }
        }

        // 确保先前缺少尾斜杠的 "classes" 不会污染 key 去重，紧随其后的 "classes/" 仍能按目录索引。
        try (URLClassLoader loader = newPatchedLoader(mixedSlash.toUri().toURL());
                URLClassLoader standard =
                        new URLClassLoader(new URL[] {mixedSlash.toUri().toURL()})) {
            ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
            try {
                assertFalse(ArchiveResourceIndex.forLoader(loader).hasFallbackUrls());
                assertEquals("from-directory", text(readUrl(standard.findResource("demo/Only.class"))));
                assertEquals(
                        "from-directory",
                        text(ArchiveResourceIndex.getClassBytesFromIndex(loader, "demo.Only", null, null)));
            } finally {
                closeIndex(loader);
            }
        }
    }

    @Test
    void manifestMalformedAndNonFileDependenciesMatchNativeBehavior(@TempDir Path dir) throws Exception {
        Path later = writeJar(
                dir.resolve("later.jar"),
                Map.of(),
                Map.of(
                        "demo/Shared.class", "later",
                        "later/Only.class", "later-only"));
        Path unknownProto = writeJar(
                dir.resolve("unknown-proto.jar"),
                Map.of("Class-Path", "unknownprotocol:dependency.jar"),
                Map.of("demo/Shared.class", "root"));
        Path httpsCp = writeJar(
                dir.resolve("https-cp.jar"),
                Map.of("Class-Path", "https://example.invalid/dependency.jar"),
                Map.of("demo/Shared.class", "root"));

        URL[] unknownUrls = {unknownProto.toUri().toURL(), later.toUri().toURL()};
        try (URLClassLoader loader = newPatchedLoader(unknownUrls);
                URLClassLoader standard = new URLClassLoader(unknownUrls)) {
            ArchiveResourceIndex.registerInitialUrls(loader, unknownUrls);
            try {
                assertFalse(ArchiveResourceIndex.forLoader(loader).hasFallbackUrls());
                assertEquals("later", text(readUrl(standard.findResource("demo/Shared.class"))));
                assertEquals(
                        "later", text(ArchiveResourceIndex.getClassBytesFromIndex(loader, "demo.Shared", null, null)));
                assertEquals("later", text(getPatchedClassBytes(loader, "demo.Shared")));
            } finally {
                closeIndex(loader);
            }
        }

        Files.createDirectories(dir.resolve("child"));
        URL aliasLater = new URL(dir.toUri().toURL(), "child/../later.jar");
        URL[] httpsUrls = {httpsCp.toUri().toURL(), later.toUri().toURL(), aliasLater};
        try (URLClassLoader loader = newPatchedLoader(httpsUrls);
                URLClassLoader standard = new URLClassLoader(httpsUrls)) {
            ArchiveResourceIndex.registerInitialUrls(loader, httpsUrls);
            try {
                assertFalse(ArchiveResourceIndex.forLoader(loader).hasFallbackUrls());
                assertEquals("later-only", text(readUrl(standard.findResource("later/Only.class"))));
                assertEquals(
                        "later-only",
                        text(ArchiveResourceIndex.getClassBytesFromIndex(loader, "later.Only", null, null)));
                assertEquals(
                        externalForms(Collections.list(standard.findResources("later/Only.class"))),
                        externalForms(Collections.list(loader.findResources("later/Only.class"))));
            } finally {
                closeIndex(loader);
            }
        }
    }

    private static void checkLoaderCache(ClassLoader loader, ArchiveResourceIndex expected, CountDownLatch start) {
        try {
            assertTrue(start.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
        for (int i = 0; i < 500_000; i++) {
            assertSame(expected, ArchiveResourceIndex.forLoader(loader));
        }
    }

    // 执行生产补丁生成的方法，无需启动 Minecraft；原方法按 URLClassLoader 读取资源。
    private static URLClassLoader newPatchedLoader(URL... urls) throws Exception {
        ClassNode node = new ClassNode();
        node.visit(V21, ACC_PUBLIC, ActualClassLoaderPatcher.TARGET, null, "java/net/URLClassLoader", null);
        node.visitField(ACC_PUBLIC, "resourceCache", "Ljava/util/Map;", null, null)
                .visitEnd();
        node.visitField(ACC_PUBLIC, "negativeResourceCache", "Ljava/util/Set;", null, null)
                .visitEnd();
        MethodVisitor ctor = node.visitMethod(ACC_PUBLIC, "<init>", "([Ljava/net/URL;)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 1);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/net/URLClassLoader", "<init>", "([Ljava/net/URL;)V", false);
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitTypeInsn(NEW, "java/util/concurrent/ConcurrentHashMap");
        ctor.visitInsn(DUP);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/util/concurrent/ConcurrentHashMap", "<init>", "()V", false);
        ctor.visitFieldInsn(PUTFIELD, ActualClassLoaderPatcher.TARGET, "resourceCache", "Ljava/util/Map;");
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(
                INVOKESTATIC,
                "java/util/concurrent/ConcurrentHashMap",
                "newKeySet",
                "()Ljava/util/concurrent/ConcurrentHashMap$KeySetView;",
                false);
        ctor.visitFieldInsn(PUTFIELD, ActualClassLoaderPatcher.TARGET, "negativeResourceCache", "Ljava/util/Set;");
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(3, 2);
        ctor.visitEnd();

        MethodNode getBytes = (MethodNode) node.visitMethod(
                ACC_PUBLIC, "getClassBytes", "(Ljava/lang/String;)[B", null, new String[] {"java/io/IOException"});
        getBytes.visitCode();
        getBytes.visitVarInsn(ALOAD, 0);
        getBytes.visitVarInsn(ALOAD, 1);
        getBytes.visitMethodInsn(
                INVOKESTATIC,
                ArchiveResourceIndexTest.class.getName().replace('.', '/'),
                "readNativeClassBytes",
                "(Ljava/net/URLClassLoader;Ljava/lang/String;)[B",
                false);
        getBytes.visitInsn(ARETURN);
        getBytes.visitMaxs(2, 2);
        getBytes.visitEnd();
        var patchGetBytes =
                ActualClassLoaderPatcher.class.getDeclaredMethod("patchGetClassBytes", MethodNode.class, boolean.class);
        patchGetBytes.setAccessible(true);
        assertEquals(true, patchGetBytes.invoke(null, getBytes, true));
        var addResources = ActualClassLoaderPatcher.class.getDeclaredMethod("addFindResources", ClassNode.class);
        addResources.setAccessible(true);
        addResources.invoke(null, node);
        byte[] bytes = ClassPatcher.writeFrames(ArchiveResourceIndexTest.class.getClassLoader(), node);
        Class<?> generated = new ClassLoader(ArchiveResourceIndexTest.class.getClassLoader()) {
            Class<?> define() {
                return defineClass(null, bytes, 0, bytes.length);
            }
        }.define();
        return (URLClassLoader) generated.getConstructor(URL[].class).newInstance((Object) urls);
    }

    public static byte[] readNativeClassBytes(URLClassLoader loader, String className) throws IOException {
        URL resource = loader.findResource(className.replace('.', '/') + ".class");
        return resource == null ? null : readUrl(resource);
    }

    private static byte[] getPatchedClassBytes(URLClassLoader loader, String name) throws Exception {
        return (byte[])
                loader.getClass().getMethod("getClassBytes", String.class).invoke(loader, name);
    }

    private static List<String> externalForms(List<URL> urls) {
        return urls.stream().map(URL::toExternalForm).toList();
    }

    private static byte[] readUrl(URL url) throws IOException {
        assertNotNull(url);
        URLConnection connection = url.openConnection();
        connection.setUseCaches(false);
        try (var stream = connection.getInputStream()) {
            return stream.readAllBytes();
        }
    }

    private static String text(byte[] bytes) {
        assertNotNull(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    @Test
    void signedPreloadPreVerifiesValidJarAndRollsBackTamperedJar(@TempDir Path dir) throws Exception {
        Path signed = writeJar(
                dir.resolve("signed-preload.jar"),
                Map.of(),
                Map.of(
                        "demo/Good.class", "good-bytes",
                        "demo/Second.class", "second-bytes"));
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
        jdkTool(dir, "jarsigner", "-keystore", "test.p12", "-storepass", "changeit", "signed-preload.jar", "fixture");

        try (URLClassLoader loader =
                new URLClassLoader(new URL[] {signed.toUri().toURL()}, null)) {
            ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
            ArchiveResourceIndex index = ArchiveResourceIndex.forLoader(loader);
            try {
                index.preloadSignedArchives(16L << 20);
                var publicCache = new ConcurrentHashMap<String, byte[]>();
                var resolved = ArchiveResourceIndex.resolveForFindClass(
                        loader, "demo/Good.class", "demo.Good", true, publicCache);
                assertNotNull(resolved);
                assertEquals("good-bytes", text(resolved.bytes));
                assertNotNull(resolved.signers);
                assertTrue(resolved.signers.length > 0);
                assertEquals(
                        0,
                        index.classCacheStats().reads(),
                        "Pre-verified signed class must hit RAM cache with zero main-thread JAR reads");
                assertTrue(index.classCacheStats().byteHits() >= 1);

                // Release preloaded entries and ensure subsequent lookup still verifies live cleanly.
                ArchiveResourceIndex.releasePreloadedClasses();
                var afterRelease = ArchiveResourceIndex.resolveForFindClass(
                        loader, "demo/Second.class", "demo.Second", true, null);
                assertNotNull(afterRelease);
                assertEquals("second-bytes", text(afterRelease.bytes));
                assertNotNull(afterRelease.signers);
                assertTrue(afterRelease.signers.length > 0);
                assertEquals(1, index.classCacheStats().reads());

                // Stress concurrent releasePreloadedClasses() against resolveForFindClass() to ensure
                // bytes and signers are always snapshotted atomically without dropping CodeSigner[].
                var stop = new AtomicBoolean(false);
                Thread releaser = new Thread(() -> {
                    while (!stop.get()) {
                        ArchiveResourceIndex.releasePreloadedClasses();
                        Thread.yield();
                    }
                });
                releaser.start();
                try {
                    for (int i = 0; i < 150; i++) {
                        index.preloadSignedArchives(16L << 20);
                        var raced = ArchiveResourceIndex.resolveForFindClass(
                                loader, "demo/Good.class", "demo.Good", true, null);
                        assertNotNull(raced);
                        assertEquals("good-bytes", text(raced.bytes));
                        assertNotNull(
                                raced.signers,
                                "Concurrent releasePreloadedClasses() must never strip signers at iteration " + i);
                        assertTrue(raced.signers.length > 0);
                    }
                } finally {
                    stop.set(true);
                    releaser.join(5000);
                }
            } finally {
                index.close();
            }
        }

        // Tamper one entry: preload must roll back and resolveForFindClass must reject with SecurityException.
        Map<String, byte[]> tamperedEntries = new LinkedHashMap<>();
        try (JarFile jf = new JarFile(signed.toFile(), false)) {
            for (JarEntry e : Collections.list(jf.entries())) {
                try (var in = jf.getInputStream(e)) {
                    tamperedEntries.put(e.getName(), in.readAllBytes());
                }
            }
        }
        tamperedEntries.put("demo/Second.class", "tampered-bytes".getBytes(StandardCharsets.UTF_8));
        Path tampered = dir.resolve("tampered-preload.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(tampered))) {
            for (var e : tamperedEntries.entrySet()) {
                out.putNextEntry(new JarEntry(e.getKey()));
                out.write(e.getValue());
                out.closeEntry();
            }
        }

        try (URLClassLoader loader =
                new URLClassLoader(new URL[] {tampered.toUri().toURL()}, null)) {
            ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
            ArchiveResourceIndex index = ArchiveResourceIndex.forLoader(loader);
            try {
                index.preloadSignedArchives(16L << 20);
                assertThrows(
                        SecurityException.class,
                        () -> ArchiveResourceIndex.resolveForFindClass(
                                loader, "demo/Second.class", "demo.Second", true, null));

                // After post-startup cache release, quiet raw inspection must keep unverified read
                // semantics without leaking SecurityException, while formal classloading still rejects.
                ArchiveResourceIndex.releaseStartupCaches();
                byte[] rawAfterRelease = ArchiveResourceIndex.getRawClassBytesQuiet(loader, "demo/Second");
                assertNotNull(rawAfterRelease);
                assertEquals("tampered-bytes", text(rawAfterRelease));
                assertNull(ArchiveResourceIndex.getRawClassHeaderQuiet(loader, "demo/Second"));
                assertThrows(
                        SecurityException.class,
                        () -> ArchiveResourceIndex.resolveForFindClass(
                                loader, "demo/Second.class", "demo.Second", true, null));
            } finally {
                index.close();
            }
        }
    }

    @Test
    void codeSourceUrlCanonicalizesPerJarAndReleaseStartupCachesDropsEntries(@TempDir Path dir) throws Exception {
        Path jar = writeJar(
                dir.resolve("shared.jar"),
                Map.of("Implementation-Title", "SharedJar"),
                Map.of("demo/One.class", "one-bytes", "demo/Two.class", "two-bytes"));
        URL[] urls = {jar.toUri().toURL()};
        try (URLClassLoader loader = new URLClassLoader(urls, null)) {
            ArchiveResourceIndex.registerInitialUrls(loader, urls);
            try {
                var r1 = ArchiveResourceIndex.resolveForFindClass(loader, "demo/One.class", "demo.One", true, null);
                var r2 = ArchiveResourceIndex.resolveForFindClass(loader, "demo/Two.class", "demo.Two", true, null);
                assertNotNull(r1);
                assertNotNull(r2);
                URL expectedJarRoot = new URL("jar", "", -1, jar.toUri().toURL().toExternalForm() + "!/");
                assertEquals(expectedJarRoot, r1.codeSourceUrl);
                assertEquals("jar", r1.codeSourceUrl.getProtocol());
                assertEquals(r1.codeSourceUrl, r2.codeSourceUrl);
                assertNotNull(r1.manifest);
                assertEquals("SharedJar", r1.manifest.getMainAttributes().getValue("Implementation-Title"));

                // Verify FMLSanityChecker-compatible path parsing on canonical jar: root URL
                String sanityPath = r1.codeSourceUrl.getPath().substring(5);
                sanityPath = sanityPath.substring(0, sanityPath.lastIndexOf('!'));
                assertTrue(sanityPath.endsWith("shared.jar"), "FMLSanityChecker path must resolve to jar: " + sanityPath);

                // Fallback JarURLConnection canonicalization preserves jar: root URL
                URL entryUrl = new URL("jar:" + jar.toUri().toURL().toExternalForm() + "!/demo/One.class");
                URLConnection conn = entryUrl.openConnection();
                assertEquals(expectedJarRoot, ArchiveResourceIndex.codeSourceUrl(conn));

                // Post-startup cleanup clears cached entries and softens Manifest while keeping lazy lookup working
                ArchiveResourceIndex.releaseStartupCaches();
                var rAfter = ArchiveResourceIndex.resolveForFindClass(loader, "demo/One.class", "demo.One", true, null);
                assertNotNull(rAfter);
                assertEquals("one-bytes", text(rAfter.bytes));
                assertEquals(expectedJarRoot, rAfter.codeSourceUrl);
                assertNotNull(rAfter.manifest);
                assertEquals("SharedJar", rAfter.manifest.getMainAttributes().getValue("Implementation-Title"));
            } finally {
                closeIndex(loader);
            }
        }
    }

    private static void jdkTool(Path dir, String tool, String... args) throws Exception {
        String exe = tool + (System.getProperty("os.name").startsWith("Windows") ? ".exe" : "");
        var command = new ArrayList<>(
                List.of(Path.of(System.getProperty("java.home"), "bin", exe).toString()));
        Collections.addAll(command, args);
        var process = new ProcessBuilder(command)
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .start();
        String diagnostic;
        try (var out = process.getInputStream()) {
            diagnostic = new String(out.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertEquals(0, process.waitFor(), diagnostic);
    }

    private static void closeIndex(ClassLoader loader) {
        ArchiveResourceIndex.forLoader(loader).close();
    }

    private static Path writeJar(Path path, Map<String, String> attributes, Map<String, String> entries)
            throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.forEach((name, value) -> manifest.getMainAttributes().putValue(name, value));
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            for (var entry : entries.entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return path;
    }
}
