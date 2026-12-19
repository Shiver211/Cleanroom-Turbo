package com.shiver.cleanroomturbo.runtime.transform;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.shiver.cleanroomturbo.patch.transform.LoliDeobfMapPatcher;
import com.shiver.cleanroomturbo.runtime.bytecode.DeobfRuntimeHelper;
import com.shiver.cleanroomturbo.runtime.cache.FastHash;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

class CompleteTransformCacheTest {
    private static final String FORGE = "net.minecraftforge.fml.common.asm.transformers.";

    private static byte[] observe(Object receiver, String name, String target, byte[] bytes) {
        var seen = (byte[][]) receiver;
        seen[0] = bytes;
        if (seen.length > 1) {
            bytes[0]++;
        }
        return bytes;
    }

    @Test
    void directForgeReplayBorrowsTheInputOnlyForVerifiedNodes() throws Throwable {
        var invoke = MethodHandles.lookup()
                .findStatic(
                        CompleteTransformCacheTest.class,
                        "observe",
                        MethodType.methodType(byte[].class, Object.class, String.class, String.class, byte[].class));
        for (String type : List.of("AccessTransformer", "ModAccessTransformer", "DeobfuscationTransformer")) {
            var seen = new byte[1][];
            var instances = new Object[] {seen};
            var node = new TransformChainCache.Node(invoke, "", "", null, null, null, FORGE + type, true, true, false);
            var pipeline = new TransformChainCache.Pipeline(
                    List.of(), instances, instances, new TransformChainCache.Node[] {node}, "test");
            byte[] input = {1, 2};
            TransformChainCache.replay(pipeline, 0, "A", "A", input);
            assertSame(input, seen[0], type);
            var unverified =
                    new TransformChainCache.Node(invoke, "", "", null, null, null, FORGE + type, false, true, false);
            assertFalse(unverified.readOnlyReplay());
        }
    }

    @Test
    void replayIsolatesMutatingWrappersAndThirdPartyNodesFromSharedOutput() throws Throwable {
        var invoke = MethodHandles.lookup()
                .findStatic(
                        CompleteTransformCacheTest.class,
                        "observe",
                        MethodType.methodType(byte[].class, Object.class, String.class, String.class, byte[].class));
        var wrapper = new TransformChainCache.Node(
                invoke,
                "",
                "",
                null,
                null,
                CompleteTransformCacheTest.class.getDeclaredField("FORGE"),
                FORGE + "AccessTransformer",
                true,
                true,
                false);
        var custom = new TransformChainCache.Node(
                invoke, "", "", null, null, null, "fixture.AccessTransformer", true, true, false);
        var first = new byte[2][];
        var second = new byte[2][];
        var third = new byte[2][];
        Object[] instances = {first, second, third};
        var pipeline = new TransformChainCache.Pipeline(
                List.of(), instances, instances, new TransformChainCache.Node[] {custom, wrapper, custom}, "test");
        byte[] raw = {1};
        byte[] output = {2};
        var entry = new CompleteTransformCache.Entry(
                "hash",
                1,
                output,
                List.of(
                        new CompleteTransformCache.Checkpoint(0, null),
                        new CompleteTransformCache.Checkpoint(1, output),
                        new CompleteTransformCache.Checkpoint(2, output)));
        var hit = new CompleteTransformCache.Candidate(pipeline, null, "key", "hash", raw, null, entry);
        assertSame(output, hit.restore("A", "A", raw));
        assertArrayEquals(new byte[] {1}, raw);
        assertArrayEquals(new byte[] {2}, output);
        assertArrayEquals(new byte[] {2}, first[0]);
        assertArrayEquals(new byte[] {3}, second[0]);
        assertArrayEquals(new byte[] {3}, third[0]);
        assertNotSame(second[0], third[0]);
    }

    @Test
    void delegatedCheckpointClearsLockAndExcludesReentrantTransformer() throws Throwable {
        var fixture = new ReentrantTransformer();
        var invoke = MethodHandles.lookup()
                .findVirtual(ReentrantTransformer.class, "transform",
                        MethodType.methodType(byte[].class, String.class, String.class, byte[].class))
                .asType(MethodType.methodType(byte[].class, Object.class, String.class, String.class, byte[].class));
        Object[] instances = {fixture};
        var node = new TransformChainCache.Node(invoke, "", "", null, null, null, "test", true, true, false);
        var pipeline = new TransformChainCache.Pipeline(
                List.of(fixture), instances, instances, new TransformChainCache.Node[] {node}, "test");
        byte[] input = {1};
        var entry = new CompleteTransformCache.Entry(
                "hash", 1, null, List.of(new CompleteTransformCache.Checkpoint(0, null)));
        var hit = new CompleteTransformCache.Candidate(pipeline, null, "key", "hash", input, null, entry);
        var delegated = new TransformChainCache.DelegatedLock(fixture, fixture, instances, new boolean[1]);
        assertSame(input, hit.restore("A", "A", input, delegated));
        assertTrue(delegated.reentrant()[0]);
        assertEquals("legacy", fixture.excluded);
        assertFalse(fixture.isSet());
    }

    static final class ReentrantTransformer {
        boolean set = true;
        String excluded;

        public void clear() {
            set = false;
        }

        public boolean isSet() {
            return set;
        }

        public String getName() {
            return "legacy";
        }

        public void addTransformerExclusion(String name) {
            excluded = name;
        }

        byte[] transform(String name, String target, byte[] bytes) {
            assertFalse(set);
            set = true;
            return bytes;
        }
    }

    @Test
    void outputAndRepeatedCheckpointBytesAreStoredOnce() throws Exception {
        byte[] output = new byte[8192];
        byte[] middle = new byte[8192];
        middle[0] = 1;
        var entry = new CompleteTransformCache.Entry(
                "hash",
                42,
                output,
                List.of(
                        new CompleteTransformCache.Checkpoint(1, null),
                        new CompleteTransformCache.Checkpoint(2, output.clone()),
                        new CompleteTransformCache.Checkpoint(3, middle),
                        new CompleteTransformCache.Checkpoint(4, middle.clone()),
                        new CompleteTransformCache.Checkpoint(5, output.clone())));
        byte[] encoded = CompleteTransformCache.encode(entry);
        assertTrue(encoded.length < 17_000, "输出和两个检查点应只保存两份 8 KiB 数组");
        var decoded = CompleteTransformCache.decode(encoded);
        assertNull(decoded.replay().get(0).input());
        assertSame(decoded.output(), decoded.replay().get(1).input());
        assertSame(decoded.replay().get(2).input(), decoded.replay().get(3).input());
        assertSame(decoded.output(), decoded.replay().get(4).input());
        assertArrayEquals(middle, decoded.replay().get(2).input());
    }

    @Test
    void previousCheckpointFormatRemainsReadable() throws Exception {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeInt(1);
        out.writeUTF("hash");
        out.writeInt(4);
        out.writeInt(-1);
        out.writeInt(2);
        out.writeInt(2);
        out.writeInt(-1);
        out.writeInt(3);
        out.writeInt(3);
        out.write(new byte[] {1, 2, 3});
        var decoded = CompleteTransformCache.decode(bytes.toByteArray());
        assertNull(decoded.output());
        assertNull(decoded.replay().get(0).input());
        assertArrayEquals(new byte[] {1, 2, 3}, decoded.replay().get(1).input());
    }

    @Test
    void v3CodecRoundTripsFastHashAndDeobfReplay() throws Exception {
        byte[] raw = new byte[256];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) (i * 31 + 7);
        }
        long hi = FastHash.hashHi(raw);
        long lo = FastHash.hashLo(raw);
        byte[] mutated = raw.clone();
        mutated[123] ^= 1;
        assertTrue(hi != FastHash.hashHi(mutated) || lo != FastHash.hashLo(mutated));

        var deobf = new CompleteTransformCache.DeobfReplay(
                true, "a/b/Child", "a/b/Parent", new String[] {"a/b/I1", "a/b/I2"});
        var entry = new CompleteTransformCache.Entry(null, hi, lo, raw.length, mutated, List.of(), deobf);
        byte[] encoded = CompleteTransformCache.encode(entry);
        var decoded = CompleteTransformCache.decode(encoded);
        assertNull(decoded.rawHash());
        assertEquals(hi, decoded.rawHashHi());
        assertEquals(lo, decoded.rawHashLo());
        assertEquals(raw.length, decoded.rawLength());
        assertArrayEquals(mutated, decoded.output());
        assertTrue(decoded.replay().isEmpty());
        assertNotNull(decoded.deobf());
        assertTrue(decoded.deobf().merged());
        assertEquals("a/b/Child", decoded.deobf().internalName());
        assertEquals("a/b/Parent", decoded.deobf().superName());
        assertArrayEquals(new String[] {"a/b/I1", "a/b/I2"}, decoded.deobf().interfaces());
    }

    public static class StubRemapper {
        final Map<String, Map<String, String>> methodNameMaps = new ConcurrentHashMap<>();
        final AtomicInteger mergeCalls = new AtomicInteger();

        public void mergeSuperMaps(String name, String superName, String[] interfaces) {
            mergeCalls.incrementAndGet();
            methodNameMaps.put(name, Map.of());
        }
    }

    @Test
    void fastDeobfReplayRestoresHeaderAndSkipsAlreadyMergedTypes() throws Throwable {
        StubRemapper stub = new StubRemapper();
        DeobfRuntimeHelper.onSetup(
                stub, Map.of("obf/A", "named/A"), Map.of(), Map.of(), stub.methodNameMaps, new ConcurrentHashMap<>());
        try {
            assertTrue(DeobfRuntimeHelper.canFastReplayDeobf());
            DeobfRuntimeHelper.replayCachedDeobf(false, "mod/Plain", "java/lang/Object", new String[] {"mod/Api"});
            assertEquals(0, stub.mergeCalls.get());
            var hdr = DeobfRuntimeHelper.getCachedSuperHeader("mod/Plain");
            assertNotNull(hdr);
            assertEquals("java/lang/Object", hdr.superName);
            assertArrayEquals(new String[] {"mod/Api"}, hdr.interfaces);

            DeobfRuntimeHelper.replayCachedDeobf(true, "mod/Sub", "net/minecraft/Block", new String[0]);
            assertEquals(1, stub.mergeCalls.get());
            DeobfRuntimeHelper.replayCachedDeobf(true, "mod/Sub", "net/minecraft/Block", new String[0]);
            assertEquals(1, stub.mergeCalls.get());
        } finally {
            DeobfRuntimeHelper.onSetup(null, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    public static class StubProxy {
        private boolean isActive;

        StubProxy(boolean isActive) {
            this.isActive = isActive;
        }
    }

    @Test
    void inactiveMixinProxiesAreExcludedAndPreMixinSubRegionIsCompiled() throws Throwable {
        var invoke = MethodHandles.lookup()
                .findStatic(
                        CompleteTransformCacheTest.class,
                        "observe",
                        MethodType.methodType(byte[].class, Object.class, String.class, String.class, byte[].class));
        StubProxy dead1 = new StubProxy(false);
        StubProxy dead2 = new StubProxy(false);
        StubProxy active = new StubProxy(true);
        assertFalse(MixinCacheGuard.isActiveProxy(dead1));
        assertTrue(MixinCacheGuard.isActiveProxy(active));
        assertTrue(MixinCacheGuard.isActiveProxy(new Object()));

        String mixin = "org.spongepowered.asm.mixin.transformer.Proxy";
        TransformChainCache.Context deobfCtx = t -> "deobf:" + DeobfRuntimeHelper.mappingFingerprint();
        TransformChainCache.Node[] nodes = {
            new TransformChainCache.Node(invoke, "m", "", null, null, null, mixin, true, false, false),
            new TransformChainCache.Node(
                    invoke, "d", "", null, deobfCtx, null, FORGE + "DeobfuscationTransformer", true, true, false),
            new TransformChainCache.Node(invoke, "m", "", null, null, null, mixin, true, false, false),
            new TransformChainCache.Node(invoke, "c", "", null, null, null, "mod.SomeTransformer", true, false, false),
            new TransformChainCache.Node(invoke, "m", "", null, null, null, mixin, true, false, false),
            new TransformChainCache.Node(invoke, "a", "env", null, null, null, "mod.PostMixin", true, false, true)
        };
        Object[] subjects = {dead1, new Object(), dead2, new Object(), active, new Object()};
        var pipeline = new TransformChainCache.Pipeline(List.of(), subjects, subjects, nodes, "active-mixin-test");
        var region = pipeline.plan().regions()[0];
        assertNotNull(region);
        assertEquals(0, region.start());
        assertEquals(6, region.end());
        assertArrayEquals(new int[] {1}, region.contextual(), "Deobf context must guard whole-chain region");
        assertArrayEquals(new int[] {4}, region.mixins(), "Only active Mixin proxy at index 4 should guard region");
        assertNotNull(region.preMixin(), "Pre-Mixin sub-region [0, 4) should be compiled for Mixin targets");
        assertEquals(0, region.preMixin().start());
        assertEquals(4, region.preMixin().end());
        assertArrayEquals(
                new int[] {1}, region.preMixin().contextual(), "Deobf context must guard pre-Mixin prefix region");
        assertEquals(0, region.preMixin().mixins().length);
    }

    @Test
    void loliDeobfMapPatcherPreservesIncomingMapInstance() throws Exception {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, LoliDeobfMapPatcher.TARGET, null, "java/lang/Object", null);
        var mv = cw.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "of", "(Ljava/util/Map;Z)Ljava/util/Map;", null, null);
        mv.visitCode();
        mv.visitTypeInsn(Opcodes.NEW, "java/util/HashMap");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(2, 2);
        mv.visitEnd();
        cw.visitEnd();

        byte[] patched = new LoliDeobfMapPatcher().patch(getClass().getClassLoader(), cw.toByteArray());
        assertNotNull(patched);
        Class<?> cls = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define() {
                return defineClass(LoliDeobfMapPatcher.TARGET.replace('/', '.'), patched, 0, patched.length);
            }
        }.define();
        Map<String, Object> original = new ConcurrentHashMap<>();
        Object returned = cls.getMethod("of", Map.class, boolean.class).invoke(null, original, true);
        assertSame(original, returned);
    }

    @Test
    void deobfMappingFingerprintIsOrderIndependentAndInvalidatesOnChange() {
        try {
            Map<String, String> classesA = new LinkedHashMap<>();
            classesA.put("obf/A", "named/A");
            classesA.put("obf/B", "named/cold");
            Map<String, String> classesB = new LinkedHashMap<>();
            classesB.put("obf/B", "named/cold");
            classesB.put("obf/A", "named/A");

            Map<String, Map<String, String>> fieldsA = Map.of("obf/A", Map.of("f:I", "field_1"));
            Map<String, Map<String, String>> methodsA = Map.of("obf/A", Map.of("m()V", "func_1"));

            DeobfRuntimeHelper.onSetup(null, classesA, methodsA, fieldsA, new HashMap<>(), new HashMap<>());
            String fpA = DeobfRuntimeHelper.mappingFingerprint();
            assertEquals(32, fpA.length());

            DeobfRuntimeHelper.onSetup(null, classesB, methodsA, fieldsA, new HashMap<>(), new HashMap<>());
            assertEquals(fpA, DeobfRuntimeHelper.mappingFingerprint(), "Mapping fingerprint must ignore map order");

            Map<String, String> changedClass = new LinkedHashMap<>();
            changedClass.put("obf/A", "named/A");
            changedClass.put("obf/B", "named/warm");
            DeobfRuntimeHelper.onSetup(null, changedClass, methodsA, fieldsA, new HashMap<>(), new HashMap<>());
            assertNotEquals(
                    fpA,
                    DeobfRuntimeHelper.mappingFingerprint(),
                    "Changing a class mapping must invalidate the @deobf fingerprint");

            Map<String, Map<String, String>> changedField = Map.of("obf/A", Map.of("f:I", "field_2"));
            DeobfRuntimeHelper.onSetup(null, classesA, methodsA, changedField, new HashMap<>(), new HashMap<>());
            assertNotEquals(
                    fpA,
                    DeobfRuntimeHelper.mappingFingerprint(),
                    "Changing a field mapping must invalidate the @deobf fingerprint");

            Map<String, Map<String, String>> changedMethod = Map.of("obf/A", Map.of("m()V", "func_2"));
            DeobfRuntimeHelper.onSetup(null, classesA, changedMethod, fieldsA, new HashMap<>(), new HashMap<>());
            assertNotEquals(
                    fpA,
                    DeobfRuntimeHelper.mappingFingerprint(),
                    "Changing a method mapping must invalidate the @deobf fingerprint");
        } finally {
            DeobfRuntimeHelper.onSetup(null, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        }
    }
}
