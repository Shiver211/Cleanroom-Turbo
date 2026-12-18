package com.shiver.cleanroomturbo.runtime.transform;

import com.shiver.cleanroomturbo.runtime.cache.RuntimeDiskCaches;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Isolated JVM probe running with -javaagent:cleanroom-turbo.jar to verify that user-configured
 * liveTransformers exclusions keep matching speculative transformers live across cold and warm JVMs,
 * while non-excluded speculative transformers in the same chain continue hitting CompleteTransformCache.
 */
public final class DelegatedLegacyProbe implements Opcodes {
    public static final class Hooks {
        public static final AtomicInteger observedCalls = new AtomicInteger();
        public static final AtomicInteger passiveCalls = new AtomicInteger();

        public static void reset() {
            observedCalls.set(0);
            passiveCalls.set(0);
        }

        public static byte[] onObservedUnchanged(byte[] bytes) {
            observedCalls.incrementAndGet();
            return bytes;
        }

        public static byte[] onPassiveUnchanged(byte[] bytes) {
            passiveCalls.incrementAndGet();
            return bytes;
        }
    }

    public static void main(String[] args) throws Throwable {
        String phase = args[0];
        Path work = Path.of(args[1]);
        Path jar = work.resolve("live-exclusion-fixtures.jar");
        if (!Files.exists(jar)) {
            writeFixtureJar(jar);
        }

        RuntimeDiskCaches.chains().awaitReady();
        RuntimeDiskCaches.complete().awaitReady();

        try (URLClassLoader loader =
                new URLClassLoader(new URL[] {jar.toUri().toURL()}, DelegatedLegacyProbe.class.getClassLoader())) {
            Hooks.reset();
            Object observer = loader.loadClass("fixture.ObserverTransformer")
                    .getDeclaredConstructor()
                    .newInstance();
            Object passive = loader.loadClass("fixture.PassiveTransformer")
                    .getDeclaredConstructor()
                    .newInstance();
            List<Object> chain = List.of(observer, passive);
            TransformChainCache.awaitPipeline(chain);
            byte[] sample = {4, 5, 6};
            TransformChainCache.run(chain, "demo.Observed", "demo.Observed", sample.clone());
            TransformChainCache.run(chain, "demo.Observed", "demo.Observed", sample.clone());
            check(
                    Hooks.observedCalls.get() == 2,
                    "Excluded liveTransformer was skipped: calls=" + Hooks.observedCalls.get());
            int expectedPassive = phase.equals("warm") ? 0 : 1;
            check(
                    Hooks.passiveCalls.get() == expectedPassive,
                    "Non-excluded passive transformer unexpected calls=" + Hooks.passiveCalls.get() + ", expected="
                            + expectedPassive);
        } finally {
            TransformChainCache.release();
            RuntimeDiskCaches.close();
        }
        System.out.println("LIVE_EXCLUSION " + phase + " OK");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void writeFixtureJar(Path jarPath) throws IOException {
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jarPath))) {
            writeEntry(
                    out, "net/minecraft/launchwrapper/IClassTransformer.class", generateIClassTransformerInterface());
            writeEntry(
                    out,
                    "fixture/ObserverTransformer.class",
                    generateTransformerClass("fixture/ObserverTransformer", "onObservedUnchanged"));
            writeEntry(
                    out,
                    "fixture/PassiveTransformer.class",
                    generateTransformerClass("fixture/PassiveTransformer", "onPassiveUnchanged"));
        }
    }

    private static void writeEntry(JarOutputStream out, String name, byte[] bytes) throws IOException {
        out.putNextEntry(new JarEntry(name));
        out.write(bytes);
        out.closeEntry();
    }

    private static byte[] generateIClassTransformerInterface() {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(
                V1_8,
                ACC_PUBLIC | ACC_ABSTRACT | ACC_INTERFACE,
                "net/minecraft/launchwrapper/IClassTransformer",
                null,
                "java/lang/Object",
                null);
        cw.visitMethod(ACC_PUBLIC | ACC_ABSTRACT, "transform", "(Ljava/lang/String;Ljava/lang/String;[B)[B", null, null)
                .visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateTransformerClass(String internalName, String hook) {
        String hooks = Hooks.class.getName().replace('.', '/');
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(V1_8, ACC_PUBLIC, internalName, null, "java/lang/Object", new String[] {
            "net/minecraft/launchwrapper/IClassTransformer"
        });

        MethodVisitor init = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(ALOAD, 0);
        init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();

        MethodVisitor tr =
                cw.visitMethod(ACC_PUBLIC, "transform", "(Ljava/lang/String;Ljava/lang/String;[B)[B", null, null);
        tr.visitCode();
        tr.visitVarInsn(ALOAD, 3);
        tr.visitMethodInsn(INVOKESTATIC, hooks, hook, "([B)[B", false);
        tr.visitInsn(ARETURN);
        tr.visitMaxs(2, 4);
        tr.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }
}
