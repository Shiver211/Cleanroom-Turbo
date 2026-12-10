package com.shiver.cleanroomturbo.runtime;

import com.shiver.cleanroomturbo.patch.ActualClassLoaderPatcher;
import com.shiver.cleanroomturbo.patch.SoundTransformerPatcher;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.ClassNode;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RealTransformRegressionTest implements Opcodes {
    @Test void cachesOnlyAuditedImplementationAtItsOwnCallSiteWithDetachedBytes() throws Exception {
        try (var game = RealJarPatchVerificationTest.gameLibraries()) {
            var patcher = new SoundTransformerPatcher();
            byte[] original = classBytes(game, patcher.targetInternalName());
            var baselineClass = new Step2OptimizationTest.Definer(game).define(original);
            var baseline = baselineClass.getConstructor().newInstance();
            var baselineRun = baselineClass.getMethod("transform", String.class, String.class, byte[].class);
            var patchedClass = new Step2OptimizationTest.Definer(game).define(patcher.patch(game, original));
            var patched = patchedClass.getConstructor().newInstance();
            var run = patchedClass.getMethod("transform", String.class, String.class, byte[].class);
            var memo = patchedClass.getDeclaredField("ct$lastSoundTransform");
            memo.setAccessible(true);

            String target = "paulscode.sound.Source";
            byte[] input = source("first"), expected = (byte[]) baselineRun.invoke(baseline, target, target, input);
            assertSame(input, run.invoke(patched, "other", "other", input));
            assertNull(memo.get(patched));
            byte[] first = (byte[]) run.invoke(patched, target, target, input);
            assertArrayEquals(expected, first);
            Object firstSnapshot = memo.get(patched);
            assertNotNull(firstSnapshot);
            Arrays.fill(first, (byte) 0); // callers own all outputs, even on a hit
            byte[] hit = (byte[]) run.invoke(patched, target, target, input.clone());
            assertArrayEquals(expected, hit);
            assertSame(firstSnapshot, memo.get(patched));
            Arrays.fill(hit, (byte) 0);
            assertArrayEquals(expected, (byte[]) run.invoke(patched, target, target, input));

            byte[] modified = source("other");
            assertEquals(input.length, modified.length);
            System.arraycopy(modified, 0, input, 0, input.length); // upstream changed the same array in place
            byte[] changed = (byte[]) run.invoke(patched, target, target, input);
            assertArrayEquals((byte[]) baselineRun.invoke(baseline, target, target, modified), changed);
            assertFalse(Arrays.equals(changed, expected));
            assertNotSame(firstSnapshot, memo.get(patched));
            var replaced = patchedClass.getConstructor().newInstance();
            assertNull(memo.get(replaced));
            assertArrayEquals(changed, (byte[]) run.invoke(replaced, target, target, input));
            assertNotSame(memo.get(replaced), memo.get(patched));

            var woven = new ClassNode();
            new ClassReader(original).accept(woven, 0);
            woven.sourceFile = "another-implementation.java";
            var out = new ClassWriter(0); woven.accept(out);
            assertNull(patcher.patch(game, out.toByteArray()));
        }
    }

    @Test void patchedFoundationMethodAlwaysInvokesInstalledHolderAndNeverRetriesIt() throws Exception {
        try (var game = RealJarPatchVerificationTest.gameLibraries()) {
            var patcher = new ActualClassLoaderPatcher();
            var patched = new ClassNode();
            new ClassReader(patcher.patch(game, classBytes(game, patcher.targetInternalName()))).accept(patched, 0);
            var method = patched.methods.stream().filter(m -> "runTransformers".equals(m.name)).findFirst().orElseThrow();
            // Execute the real patched method without bootstrapping a Minecraft instance. Keep its holder field and ABI.
            var shell = new ClassWriter(0);
            shell.visit(patched.version, ACC_PUBLIC, patched.name, null, "java/lang/Object", null);
            String holderName = "top/outlands/foundation/boot/TransformerHolder";
            shell.visitField(ACC_PUBLIC | ACC_STATIC, "transformerHolder", "L" + holderName + ";", null, null).visitEnd();
            var ctor = shell.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
            ctor.visitCode(); ctor.visitVarInsn(ALOAD, 0); ctor.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            ctor.visitInsn(RETURN); ctor.visitMaxs(1, 1); ctor.visitEnd();
            method.access = ACC_PUBLIC; method.accept(shell);
            var hostClass = new Step2OptimizationTest.Definer(game).define(shell.toByteArray());
            var host = hostClass.getConstructor().newInstance();
            var holder = game.loadClass(holderName.replace('/', '.')).getConstructor().newInstance();
            hostClass.getField("transformerHolder").set(null, holder);
            var fn = holder.getClass().getField("runTransformersFunction");
            var calls = new AtomicInteger();
            var failure = new IllegalStateException("do not retry");
            fn.set(holder, Proxy.newProxyInstance(game, new Class<?>[]{fn.getType()}, (ignored, m, args) -> {
                if (calls.incrementAndGet() == 2) throw failure;
                byte[] bytes = (byte[]) args[2]; bytes[0]++; return bytes;
            }));
            var run = hostClass.getMethod(method.name, String.class, String.class, byte[].class);
            byte[] bytes = {2};
            assertSame(bytes, run.invoke(host, "n", "N", bytes));
            assertEquals(3, bytes[0]);
            assertSame(failure, assertThrows(InvocationTargetException.class, () -> run.invoke(host, "n", "N", bytes)).getCause());
            assertEquals(2, calls.get());
        }
    }

    private static byte[] source(String field) {
        var cw = new ClassWriter(0);
        cw.visit(V1_8, ACC_PUBLIC, "paulscode/sound/Source", null, "java/lang/Object", null);
        cw.visitField(ACC_PUBLIC, field, "B", null, null).visitEnd(); cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] classBytes(ClassLoader loader, String name) throws Exception {
        try (var in = loader.getResourceAsStream(name + ".class")) { assertNotNull(in); return in.readAllBytes(); }
    }
}
