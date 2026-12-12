package com.shiver.cleanroomturbo.runtime.transform;

import org.junit.jupiter.api.Test;
import java.io.*;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.*;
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
}
