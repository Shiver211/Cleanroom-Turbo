package com.shiver.cleanroomturbo.runtime.discovery;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.shiver.cleanroomturbo.patch.classloader.FoundationBytecodeProviderPatcher;
import com.shiver.cleanroomturbo.runtime.bytecode.DeobfRuntimeHelper;
import com.shiver.cleanroomturbo.runtime.integration.TestClassLoader;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.jar.Attributes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Step2OptimizationTest {
    // Loaded afresh after applying the production scope patch. All collaborators are JDK interfaces.
    public static class Dispatch {
        public UnaryOperator<byte[]> dispatcher;

        public byte[] applyTransformers(String name, String target, byte[] bytes) {
            return bytes == null ? null : dispatcher.apply(bytes);
        }
    }

    private static Class<?> patchedDispatch() throws IOException {
        var parent = Dispatch.class.getClassLoader();
        try (var in = parent.getResourceAsStream(Dispatch.class.getName().replace('.', '/') + ".class")) {
            assertNotNull(in);
            return new TestClassLoader(parent)
                    .define(new FoundationBytecodeProviderPatcher().patch(parent, in.readAllBytes()));
        }
    }

    static class Rule implements UnaryOperator<byte[]> {
        int tag;
        int calls;

        Rule(int tag) {
            this.tag = tag;
        }

        public byte[] apply(byte[] input) {
            calls++;
            input[0] += (byte) tag;
            return input;
        }
    }

    @Test
    void sameInputStillRunsCurrentInstanceRuleAndWrapper() throws Exception {
        var type = patchedDispatch();
        var host = type.getConstructor().newInstance();
        var dispatch = type.getField("dispatcher");
        var run = type.getMethod("applyTransformers", String.class, String.class, byte[].class);
        var rule = new Rule(1);
        dispatch.set(host, rule);
        byte[] raw = {1};
        assertSame(raw, run.invoke(host, "n", "N", raw));
        assertEquals(2, raw[0]);
        rule.tag = 4;
        run.invoke(host, "n", "N", raw);
        assertEquals(6, raw[0]);
        assertEquals(2, rule.calls);
        var replacement = new Rule(2);
        var wrapperCalls = new AtomicInteger();
        dispatch.set(host, (UnaryOperator<byte[]>) b -> {
            wrapperCalls.incrementAndGet();
            return replacement.apply(b);
        });
        run.invoke(host, "n", "N", raw);
        assertEquals(8, raw[0]);
        assertEquals(1, replacement.calls);
        assertEquals(1, wrapperCalls.get());
    }

    @Test
    void restoresOuterRawInputOnReturnAndThrowWithoutRetry() throws Exception {
        var type = patchedDispatch();
        var host = type.getConstructor().newInstance();
        var dispatch = type.getField("dispatcher");
        var run = type.getMethod("applyTransformers", String.class, String.class, byte[].class);
        byte[] outer = {1};
        byte[] inner = {2};
        byte[] previous = DeobfRuntimeHelper.enterTransform(outer);
        var calls = new AtomicInteger();
        var failure = new IllegalStateException("first and only call");
        try {
            dispatch.set(host, (UnaryOperator<byte[]>) b -> {
                assertSame(inner, DeobfRuntimeHelper.enterTransform(inner));
                if (calls.incrementAndGet() == 1) {
                    throw failure;
                }
                return b;
            });
            assertSame(
                    failure,
                    assertThrows(InvocationTargetException.class, () -> run.invoke(host, "n", "N", inner))
                            .getCause());
            assertEquals(1, calls.get());
            assertSame(outer, DeobfRuntimeHelper.enterTransform(outer));
            assertSame(inner, run.invoke(host, "n", "N", inner));
            assertSame(outer, DeobfRuntimeHelper.enterTransform(outer));
            assertNull(run.invoke(host, "n", "N", null));
            assertSame(outer, DeobfRuntimeHelper.enterTransform(outer));
        } finally {
            DeobfRuntimeHelper.exitTransform(previous);
        }
    }

    private static DiscoveryDiskCache.Entry entry(String id) {
        var attrs = new Attributes();
        attrs.putValue("MixinConfigs", id + ".json");
        return new DiscoveryDiskCache.Entry(
                "jar-" + id,
                "meta-" + id,
                new ModDiscoveryRuntimeHelper.EarlyScannedJar(
                        attrs, List.of(id), "FML", true, false, true, "core." + id, null));
    }

    @Test
    void diskCacheRoundTripAndOldFormatRejection(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(DiscoveryDiskCache.FILE_NAME);
        DiscoveryDiskCache.save(file, "mods", Map.of("file", entry("one")));
        var record = DiscoveryDiskCache.load(file, "mods").get("file");
        assertEquals("jar-one", record.archiveHash());
        assertEquals("meta-one", record.metaHash());
        assertEquals(List.of("one"), record.data().modIds);
        assertEquals("one.json", record.data().manifestAttrs.getValue("MixinConfigs"));
        assertEquals("core.one", record.data().corePlugin);
        assertNull(record.data().tweakClass);
        assertTrue(record.data().hasMixins && record.data().containsFmlMod && !record.data().forceLoadAsMod);
        assertTrue(DiscoveryDiskCache.load(file, "other registry").isEmpty());
        byte[] old = Files.readAllBytes(file);
        ByteBuffer.wrap(old).putInt(4, 1);
        Files.write(file, old);
        assertTrue(DiscoveryDiskCache.load(file, "mods").isEmpty());
    }

    @Test
    void unsuccessfulPublicationLeavesPreviousCacheIntact(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(DiscoveryDiskCache.FILE_NAME);
        DiscoveryDiskCache.save(file, "mods", Map.of("old", entry("valid")));
        byte[] published = Files.readAllBytes(file);
        var oversized = entry("new");
        oversized.data().manifestAttrs.putValue("Large", "x".repeat(65536)); // too long for writeUTF
        DiscoveryDiskCache.save(file, "mods", Map.of("new", oversized));
        assertArrayEquals(published, Files.readAllBytes(file));
        try (var paths = Files.list(dir)) {
            assertEquals(1, paths.count());
        }
    }

    @Test
    void concurrentPublishersLeaveOnlyCompleteSnapshots(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(DiscoveryDiskCache.FILE_NAME);
        Path unrelated = dir.resolve(file.getFileName() + ".tmp");
        Files.writeString(unrelated, "not owned by any writer");
        var barrier = new CyclicBarrier(4);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var writers = new ArrayList<Future<?>>();
            for (int i = 0; i < 4; i++) {
                String generation = "g" + i;
                writers.add(pool.submit(() -> {
                    var records = new HashMap<String, DiscoveryDiskCache.Entry>();
                    for (int n = 0; n < 128; n++) {
                        records.put("path/" + n, entry(generation));
                    }
                    barrier.await(10, TimeUnit.SECONDS);
                    for (int n = 0; n < 5; n++) {
                        DiscoveryDiskCache.save(file, "mods", records);
                    }
                    return null;
                }));
            }
            for (Future<?> writer : writers) {
                writer.get(30, TimeUnit.SECONDS);
            }
        }
        var loaded = DiscoveryDiskCache.load(file, "mods");
        assertEquals(128, loaded.size());
        assertEquals(
                1L,
                loaded.values().stream().map(e -> e.data().modIds).distinct().count());
        assertEquals("not owned by any writer", Files.readString(unrelated));
        try (var paths = Files.list(dir)) {
            assertEquals(2, paths.count());
        }
    }
}
