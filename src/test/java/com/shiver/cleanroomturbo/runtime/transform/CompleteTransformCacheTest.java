package com.shiver.cleanroomturbo.runtime.transform;

import com.shiver.cleanroomturbo.patch.transform.LoliDeobfMapPatcher;
import com.shiver.cleanroomturbo.runtime.bytecode.DeobfRuntimeHelper;
import com.shiver.cleanroomturbo.runtime.cache.FastHash;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import java.io.*;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class CompleteTransformCacheTest {
    private static final String FORGE = "net.minecraftforge.fml.common.asm.transformers.";

    private static byte[] observe(Object receiver, String name, String target, byte[] bytes) {
        var seen = (byte[][]) receiver;
        seen[0] = bytes;
        if (seen.length > 1) bytes[0]++;
        return bytes;
    }

    @Test void directForgeReplayBorrowsTheInputOnlyForVerifiedNodes() throws Throwable {
        var invoke = MethodHandles.lookup().findStatic(CompleteTransformCacheTest.class, "observe",
                MethodType.methodType(byte[].class, Object.class, String.class, String.class, byte[].class));
        for (String type : List.of("AccessTransformer", "ModAccessTransformer", "DeobfuscationTransformer")) {
            var seen = new byte[1][];
            var instances = new Object[]{seen};
            var node = new TransformChainCache.Node(invoke, "", "", null, null, null, FORGE + type, true, true, false);
            var pipeline = new TransformChainCache.Pipeline(List.of(), instances, instances,
                    new TransformChainCache.Node[]{node}, "test");
            byte[] input = {1, 2};
            TransformChainCache.replay(pipeline, 0, "A", "A", input);
            assertSame(input, seen[0], type);
            var unverified = new TransformChainCache.Node(invoke, "", "", null, null, null, FORGE + type, false, true, false);
            assertFalse(unverified.readOnlyReplay());
        }
    }

    @Test void replayIsolatesMutatingWrappersAndThirdPartyNodesFromSharedOutput() throws Throwable {
        var invoke = MethodHandles.lookup().findStatic(CompleteTransformCacheTest.class, "observe",
                MethodType.methodType(byte[].class, Object.class, String.class, String.class, byte[].class));
        var wrapper = new TransformChainCache.Node(invoke, "", "", null, null,
                CompleteTransformCacheTest.class.getDeclaredField("FORGE"), FORGE + "AccessTransformer", true, true, false);
        var custom = new TransformChainCache.Node(invoke, "", "", null, null, null,
                "fixture.AccessTransformer", true, true, false);
        var first = new byte[2][];
        var second = new byte[2][];
        var third = new byte[2][];
        Object[] instances = {first, second, third};
        var pipeline = new TransformChainCache.Pipeline(List.of(), instances, instances,
                new TransformChainCache.Node[]{custom, wrapper, custom}, "test");
        byte[] raw = {1}, output = {2};
        var entry = new CompleteTransformCache.Entry("hash", 1, output, List.of(
                new CompleteTransformCache.Checkpoint(0, null),
                new CompleteTransformCache.Checkpoint(1, output),
                new CompleteTransformCache.Checkpoint(2, output)));
        var hit = new CompleteTransformCache.Candidate(pipeline, null, "key", "hash", raw, null, entry);
        assertSame(output, hit.restore("A", "A", raw));
        assertArrayEquals(new byte[]{1}, raw);
        assertArrayEquals(new byte[]{2}, output);
        assertArrayEquals(new byte[]{2}, first[0]);
        assertArrayEquals(new byte[]{3}, second[0]);
        assertArrayEquals(new byte[]{3}, third[0]);
        assertNotSame(second[0], third[0]);
    }

    @Test void outputAndRepeatedCheckpointBytesAreStoredOnce() throws Exception {
        byte[] output=new byte[8192], middle=new byte[8192]; middle[0]=1;
        var entry=new CompleteTransformCache.Entry("hash",42,output,List.of(
                new CompleteTransformCache.Checkpoint(1,null),
                new CompleteTransformCache.Checkpoint(2,output.clone()),
                new CompleteTransformCache.Checkpoint(3,middle),
                new CompleteTransformCache.Checkpoint(4,middle.clone()),
                new CompleteTransformCache.Checkpoint(5,output.clone())));
        byte[] encoded=CompleteTransformCache.encode(entry);
        assertTrue(encoded.length<17_000,"输出和两个检查点应只保存两份 8 KiB 数组");
        var decoded=CompleteTransformCache.decode(encoded);
        assertNull(decoded.replay().get(0).input());
        assertSame(decoded.output(),decoded.replay().get(1).input());
        assertSame(decoded.replay().get(2).input(),decoded.replay().get(3).input());
        assertSame(decoded.output(),decoded.replay().get(4).input());
        assertArrayEquals(middle,decoded.replay().get(2).input());
    }

    @Test void previousCheckpointFormatRemainsReadable() throws Exception {
        var bytes=new ByteArrayOutputStream(); var out=new DataOutputStream(bytes);
        out.writeInt(1); out.writeUTF("hash"); out.writeInt(4); out.writeInt(-1); out.writeInt(2);
        out.writeInt(2); out.writeInt(-1);
        out.writeInt(3); out.writeInt(3); out.write(new byte[]{1,2,3});
        var decoded=CompleteTransformCache.decode(bytes.toByteArray());
        assertNull(decoded.output()); assertNull(decoded.replay().get(0).input());
        assertArrayEquals(new byte[]{1,2,3},decoded.replay().get(1).input());
    }

    @Test void v3CodecRoundTripsFastHashAndDeobfReplay() throws Exception {
        byte[] raw = new byte[256];
        for (int i = 0; i < raw.length; i++) raw[i] = (byte) (i * 31 + 7);
        long hi = FastHash.hashHi(raw), lo = FastHash.hashLo(raw);
        byte[] mutated = raw.clone();
        mutated[123] ^= 1;
        assertTrue(hi != FastHash.hashHi(mutated) || lo != FastHash.hashLo(mutated));

        var deobf = new CompleteTransformCache.DeobfReplay(true, "a/b/Child", "a/b/Parent", new String[]{"a/b/I1", "a/b/I2"});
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
        assertArrayEquals(new String[]{"a/b/I1", "a/b/I2"}, decoded.deobf().interfaces());
    }

    public static class StubRemapper {
        final Map<String, Map<String, String>> methodNameMaps = new ConcurrentHashMap<>();
        final AtomicInteger mergeCalls = new AtomicInteger();
        public void mergeSuperMaps(String name, String superName, String[] interfaces) {
            mergeCalls.incrementAndGet();
            methodNameMaps.put(name, Map.of());
        }
    }

    @Test void fastDeobfReplayRestoresHeaderAndSkipsAlreadyMergedTypes() throws Throwable {
        StubRemapper stub = new StubRemapper();
        DeobfRuntimeHelper.onSetup(stub, Map.of("obf/A", "named/A"), Map.of(), Map.of(),
                stub.methodNameMaps, new ConcurrentHashMap<>());
        try {
            assertTrue(DeobfRuntimeHelper.canFastReplayDeobf());
            DeobfRuntimeHelper.replayCachedDeobf(false, "mod/Plain", "java/lang/Object", new String[]{"mod/Api"});
            assertEquals(0, stub.mergeCalls.get());
            var hdr = DeobfRuntimeHelper.getCachedSuperHeader("mod/Plain");
            assertNotNull(hdr);
            assertEquals("java/lang/Object", hdr.superName);
            assertArrayEquals(new String[]{"mod/Api"}, hdr.interfaces);

            DeobfRuntimeHelper.replayCachedDeobf(true, "mod/Sub", "net/minecraft/Block", new String[0]);
            assertEquals(1, stub.mergeCalls.get());
            DeobfRuntimeHelper.replayCachedDeobf(true, "mod/Sub", "net/minecraft/Block", new String[0]);
            assertEquals(1, stub.mergeCalls.get());
        } finally {
            DeobfRuntimeHelper.onSetup(null, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    @Test void loliDeobfMapPatcherPreservesIncomingMapInstance() throws Exception {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, LoliDeobfMapPatcher.TARGET, null, "java/lang/Object", null);
        var mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "of", "(Ljava/util/Map;Z)Ljava/util/Map;", null, null);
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
            Class<?> define() { return defineClass(LoliDeobfMapPatcher.TARGET.replace('/', '.'), patched, 0, patched.length); }
        }.define();
        Map<String, Object> original = new ConcurrentHashMap<>();
        Object returned = cls.getMethod("of", Map.class, boolean.class).invoke(null, original, true);
        assertSame(original, returned);
    }
}
