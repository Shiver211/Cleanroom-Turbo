package com.shiver.cleanroomturbo.runtime.transform;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.shiver.cleanroomturbo.patch.classloader.ActualClassLoaderPatcher;
import com.shiver.cleanroomturbo.patch.transform.AccessTransformerPatcher;
import com.shiver.cleanroomturbo.patch.transform.DeobfuscationPatcher;
import com.shiver.cleanroomturbo.patch.transform.FmlTransformerPatcher;
import com.shiver.cleanroomturbo.patch.transform.SoundTransformerPatcher;
import com.shiver.cleanroomturbo.runtime.bytecode.DeobfRuntimeHelper;
import com.shiver.cleanroomturbo.runtime.integration.RealJarPatchVerificationTest;
import com.shiver.cleanroomturbo.runtime.integration.TestClassLoader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

class RealTransformRegressionTest implements Opcodes {
    @Test
    void cachesOnlyAuditedImplementationAtItsOwnCallSiteWithDetachedBytes() throws Exception {
        try (var game = RealJarPatchVerificationTest.gameLibraries()) {
            var patcher = new SoundTransformerPatcher();
            byte[] original = classBytes(game, patcher.targetInternalName());
            var baselineClass = new TestClassLoader(game).define(original);
            var baseline = baselineClass.getConstructor().newInstance();
            var baselineRun = baselineClass.getMethod("transform", String.class, String.class, byte[].class);
            var patchedClass = new TestClassLoader(game).define(patcher.patch(game, original));
            var patched = patchedClass.getConstructor().newInstance();
            var run = patchedClass.getMethod("transform", String.class, String.class, byte[].class);
            var memo = patchedClass.getDeclaredField("ct$lastSoundTransform");
            memo.setAccessible(true);

            String target = "paulscode.sound.Source";
            byte[] input = source("first");
            byte[] expected = (byte[]) baselineRun.invoke(baseline, target, target, input);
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
            var out = new ClassWriter(0);
            woven.accept(out);
            assertNull(patcher.patch(game, out.toByteArray()));
        }
    }

    @Test
    void patchedFoundationMethodAlwaysInvokesInstalledHolderAndNeverRetriesIt() throws Exception {
        try (var game = RealJarPatchVerificationTest.gameLibraries()) {
            var patcher = new ActualClassLoaderPatcher();
            var patched = new ClassNode();
            new ClassReader(patcher.patch(game, classBytes(game, patcher.targetInternalName()))).accept(patched, 0);
            var method = patched.methods.stream()
                    .filter(m -> "runTransformers".equals(m.name))
                    .findFirst()
                    .orElseThrow();
            // Execute the real patched method without bootstrapping a Minecraft instance. Keep its holder field and
            // ABI.
            var shell = new ClassWriter(0);
            shell.visit(patched.version, ACC_PUBLIC, patched.name, null, "java/lang/Object", null);
            String holderName = "top/outlands/foundation/boot/TransformerHolder";
            shell.visitField(ACC_PUBLIC | ACC_STATIC, "transformerHolder", "L" + holderName + ";", null, null)
                    .visitEnd();
            var ctor = shell.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
            ctor.visitCode();
            ctor.visitVarInsn(ALOAD, 0);
            ctor.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            ctor.visitInsn(RETURN);
            ctor.visitMaxs(1, 1);
            ctor.visitEnd();
            method.access = ACC_PUBLIC;
            method.accept(shell);
            var hostClass = new TestClassLoader(game).define(shell.toByteArray());
            var host = hostClass.getConstructor().newInstance();
            var holder = game.loadClass(holderName.replace('/', '.'))
                    .getConstructor()
                    .newInstance();
            hostClass.getField("transformerHolder").set(null, holder);
            var fn = holder.getClass().getField("runTransformersFunction");
            var calls = new AtomicInteger();
            var failure = new IllegalStateException("do not retry");
            fn.set(holder, Proxy.newProxyInstance(game, new Class<?>[] {fn.getType()}, (ignored, m, args) -> {
                if (calls.incrementAndGet() == 2) {
                    throw failure;
                }
                byte[] bytes = (byte[]) args[2];
                bytes[0]++;
                return bytes;
            }));
            var run = hostClass.getMethod(method.name, String.class, String.class, byte[].class);
            byte[] bytes = {2};
            assertSame(bytes, run.invoke(host, "n", "N", bytes));
            assertEquals(3, bytes[0]);
            assertSame(
                    failure,
                    assertThrows(InvocationTargetException.class, () -> run.invoke(host, "n", "N", bytes))
                            .getCause());
            assertEquals(2, calls.get());
        }
    }

    /** Child-first loader for a target class + its package-private inner classes. */
    private static final class PatchedTargetLoader extends ClassLoader {
        private final ClassLoader backing;
        private final String targetBinaryName;
        private final byte[] patchedTarget;

        PatchedTargetLoader(ClassLoader backing, String targetInternalName, byte[] patchedTarget) {
            super(backing);
            this.backing = backing;
            this.targetBinaryName = targetInternalName.replace('/', '.');
            this.patchedTarget = patchedTarget;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(targetBinaryName)) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    c = defineClass(name, patchedTarget, 0, patchedTarget.length);
                }
                if (resolve) {
                    resolveClass(c);
                }
                return c;
            }
            if (name.startsWith(targetBinaryName + "$")) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    try (var in = backing.getResourceAsStream(name.replace('.', '/') + ".class")) {
                        if (in == null) {
                            throw new ClassNotFoundException(name);
                        }
                        byte[] b = in.readAllBytes();
                        c = defineClass(name, b, 0, b.length);
                    } catch (Exception e) {
                        throw new ClassNotFoundException(name, e);
                    }
                }
                if (resolve) {
                    resolveClass(c);
                }
                return c;
            }
            return super.loadClass(name, resolve);
        }
    }

    @Test
    void accessTransformerMemoizesPerInstanceAndInvalidatesOnModifierChange() throws Exception {
        try (var game = RealJarPatchVerificationTest.gameLibraries()) {
            var patcher = new AccessTransformerPatcher();
            byte[] original = classBytes(game, patcher.targetInternalName());
            var patchedLoader =
                    new PatchedTargetLoader(game, patcher.targetInternalName(), patcher.patch(game, original));
            var patchedClass =
                    patchedLoader.loadClass(patcher.targetInternalName().replace('/', '.'));
            var ctor = patchedClass.getDeclaredConstructor(Class.class);
            ctor.setAccessible(true);
            var processAT =
                    patchedClass.getDeclaredMethod("processATFile", game.loadClass("com.google.common.io.CharSource"));
            processAT.setAccessible(true);
            var wrapCharSource =
                    game.loadClass("com.google.common.io.CharSource").getMethod("wrap", CharSequence.class);
            var run = patchedClass.getMethod("transform", String.class, String.class, byte[].class);
            var memoField = patchedClass.getDeclaredField("ct$atMemo");
            memoField.setAccessible(true);

            var at1 = ctor.newInstance(patchedClass);
            var at2 = ctor.newInstance(patchedClass);
            processAT.invoke(at1, wrapCharSource.invoke(null, "public example.AtTarget f1\n"));

            byte[] input = atTargetClass(ACC_PRIVATE, ACC_PRIVATE);
            // Unrelated class does not touch memo cache
            assertSame(input, run.invoke(at1, "example.Other", "example.Other", input));
            assertNull(memoField.get(at1));

            byte[] first = (byte[]) run.invoke(at1, "example.AtTarget", "example.AtTarget", input);
            assertEquals(ACC_PUBLIC, fieldAccess(first, "f1"));
            assertEquals(ACC_PRIVATE, fieldAccess(first, "f2"));
            Object cache1 = memoField.get(at1);
            assertNotNull(cache1);
            assertNull(memoField.get(at2));

            var afterRule = new TransformSnapshotCache.RuleState[] {
                new TransformSnapshotCache.RuleState("f1", "", ACC_PUBLIC, false, false, false, ACC_PRIVATE, ACC_PUBLIC)
            };
            assertArrayEquals(
                    first,
                    TransformSnapshotCache.lookup(
                            (TransformSnapshotCache) cache1, "example.AtTarget", input, afterRule));

            // Mutating returned array must not corrupt cache
            byte[] firstCopy = first.clone();
            Arrays.fill(first, (byte) 0);
            byte[] hit = (byte[]) run.invoke(at1, "example.AtTarget", "example.AtTarget", input.clone());
            assertArrayEquals(firstCopy, hit);
            assertSame(cache1, memoField.get(at1));

            var modifiers = patchedClass.getDeclaredMethod("getModifiers");
            modifiers.setAccessible(true);
            var getRules = game.loadClass("com.google.common.collect.Multimap").getMethod("get", Object.class);
            var rules = (List<?>) getRules.invoke(modifiers.invoke(at1), "example.AtTarget");
            Object rule = rules.getFirst();
            setField(rule.getClass(), rule, "targetAccess", ACC_PROTECTED);
            byte[] protectedField = (byte[]) run.invoke(at1, "example.AtTarget", "example.AtTarget", input);
            assertEquals(ACC_PROTECTED, fieldAccess(protectedField, "f1"));
            setField(rule.getClass(), rule, "targetAccess", ACC_PUBLIC);

            // Adding a new modifier rule for the same class invalidates the token and recomputes
            processAT.invoke(at1, wrapCharSource.invoke(null, "public example.AtTarget f2\n"));
            byte[] afterNewRule = (byte[]) run.invoke(at1, "example.AtTarget", "example.AtTarget", input);
            assertEquals(ACC_PUBLIC, fieldAccess(afterNewRule, "f1"));
            assertEquals(ACC_PUBLIC, fieldAccess(afterNewRule, "f2"));

            // In-place input mutation misses and recomputes
            byte[] modifiedInput = atTargetClass(ACC_PROTECTED, ACC_PROTECTED);
            assertEquals(input.length, modifiedInput.length);
            System.arraycopy(modifiedInput, 0, input, 0, input.length);
            byte[] recomputed = (byte[]) run.invoke(at1, "example.AtTarget", "example.AtTarget", input);
            assertEquals(ACC_PUBLIC, fieldAccess(recomputed, "f1"));
            assertEquals(ACC_PUBLIC, fieldAccess(recomputed, "f2"));

            processAT.invoke(
                    at1, wrapCharSource.invoke(null, "public+f example.AtTarget f1\npublic-f example.AtTarget f1\n"));
            assertEquals(
                    ACC_PUBLIC,
                    fieldAccess((byte[]) run.invoke(at1, "example.AtTarget", "example.AtTarget", input), "f1"));
            Collections.swap(rules, rules.size() - 1, rules.size() - 2);
            assertEquals(
                    ACC_PUBLIC | ACC_FINAL,
                    fieldAccess((byte[]) run.invoke(at1, "example.AtTarget", "example.AtTarget", input), "f1"));

            // Woven/non-stock AccessTransformer is ignored
            var woven = new ClassNode();
            new ClassReader(original).accept(woven, 0);
            woven.sourceFile = "custom-at.java";
            var out = new ClassWriter(0);
            woven.accept(out);
            assertNull(patcher.patch(game, out.toByteArray()));
        }
    }

    @Test
    void eventSubscriberPreservesForgeStackRepairAndPrivateFailure() throws Exception {
        try (var game = RealJarPatchVerificationTest.gameLibraries()) {
            var patcher = new FmlTransformerPatcher.SubscriberPatcher();
            byte[] original = classBytes(game, patcher.targetInternalName());
            var patchedLoader =
                    new PatchedTargetLoader(game, patcher.targetInternalName(), patcher.patch(game, original));
            var patchedClass =
                    patchedLoader.loadClass(patcher.targetInternalName().replace('/', '.'));
            var instance = patchedClass.getConstructor().newInstance();
            var run = patchedClass.getMethod("transform", String.class, String.class, byte[].class);

            var stock = game.loadClass(patchedClass.getName()).getConstructor().newInstance();
            var stockRun = stock.getClass().getMethod("transform", String.class, String.class, byte[].class);
            byte[] raw = subscriberClass(ACC_PUBLIC, ACC_PUBLIC, false);
            byte[] edited = subscriberClass(ACC_PUBLIC, ACC_PUBLIC, true);
            assertEquals(raw.length, edited.length);
            run.invoke(instance, "example.SubTarget", "example.SubTarget", raw);
            byte[] prevRaw = DeobfRuntimeHelper.enterTransform(raw);
            try {
                System.arraycopy(edited, 0, raw, 0, raw.length); // upstream reused the buffer; max_stack is still 0
                byte[] fixed = (byte[]) run.invoke(instance, "example.SubTarget", "example.SubTarget", raw);
                assertEquals(1, readClass(fixed).methods.getFirst().maxStack);
                byte[] expected = (byte[]) stockRun.invoke(stock, "example.SubTarget", "example.SubTarget", raw);
                assertArrayEquals(expected, fixed);
                Arrays.fill(fixed, (byte) 0);
                assertArrayEquals(
                        expected, (byte[]) run.invoke(instance, "example.SubTarget", "example.SubTarget", raw.clone()));
            } finally {
                DeobfRuntimeHelper.exitTransform(prevRaw);
            }
            // With no dispatcher scope, never assume that an already-public subscriber has valid max_stack.
            assertEquals(
                    1,
                    readClass((byte[]) run.invoke(instance, "other", "other", edited))
                            .methods
                            .getFirst()
                            .maxStack);

            // A descriptor in the pool is not necessarily a visible annotation; Forge returns the original array.
            var invisible = readClass(edited);
            var method = invisible.methods.getFirst();
            method.invisibleAnnotations = method.visibleAnnotations;
            method.visibleAnnotations = null;
            var writer = new ClassWriter(0);
            invisible.accept(writer);
            byte[] untouched = writer.toByteArray();
            assertSame(untouched, run.invoke(instance, "example.SubTarget", "example.SubTarget", untouched));

            // Package-private method must still be made public
            byte[] pkgMethod = subscriberClass(ACC_PUBLIC, 0);
            byte[] fixedMethod = (byte[]) run.invoke(instance, "example.PkgMethod", "example.PkgMethod", pkgMethod);
            assertNotSame(pkgMethod, fixedMethod);
            assertEquals(ACC_PUBLIC, methodAccess(fixedMethod, "onEvent"));

            // Package-private class with public method must still be made public
            byte[] pkgClass = subscriberClass(0, ACC_PUBLIC);
            byte[] fixedClass = (byte[]) run.invoke(instance, "example.PkgClass", "example.PkgClass", pkgClass);
            assertNotSame(pkgClass, fixedClass);
            assertEquals(ACC_PUBLIC, classAccess(fixedClass));

            // Private @SubscribeEvent method must still throw the original RuntimeException
            byte[] privMethod = subscriberClass(ACC_PUBLIC, ACC_PRIVATE);
            var ex = assertThrows(
                    InvocationTargetException.class,
                    () -> run.invoke(instance, "example.PrivSub", "example.PrivSub", privMethod));
            assertInstanceOf(RuntimeException.class, ex.getCause());
            assertTrue(ex.getCause().getMessage().contains("Cannot apply @SubscribeEvent to private method"));
        }
    }

    @Test
    void transformCacheEnforcesBudgetsAndReturnsDetachedResults() {
        var rules = TransformSnapshotCache.NO_RULES;
        var cache = new TransformSnapshotCache(2, 8);
        byte[] a = {1};
        byte[] b = {2};
        byte[] c = {3};
        byte[] output = {10};
        TransformSnapshotCache.store(cache, "a", a.clone(), output, rules, rules);
        output[0] = 20;
        TransformSnapshotCache.store(cache, "b", b.clone(), output, rules, rules);
        byte[] hit = TransformSnapshotCache.lookup(cache, "a", a, rules); // refresh a
        assertArrayEquals(new byte[] {10}, hit);
        hit[0] = 99;
        TransformSnapshotCache.store(cache, "c", c.clone(), output, rules, rules);
        assertNull(TransformSnapshotCache.lookup(cache, "b", b, rules));
        assertArrayEquals(new byte[] {10}, TransformSnapshotCache.lookup(cache, "a", a, rules));
        byte[] large = {1, 2, 3, 4};
        TransformSnapshotCache.store(cache, "large", large.clone(), large, rules, rules);
        assertNull(TransformSnapshotCache.lookup(cache, "a", a, rules)); // 8 bytes fills the byte budget
        assertNull(TransformSnapshotCache.lookup(cache, "c", c, rules));
        assertArrayEquals(large, TransformSnapshotCache.lookup(cache, "large", large, rules));
    }

    @Test
    void deobfUsesCurrentParentMappingsForIdenticalChildBytes() throws Exception {
        try (var game = RealJarPatchVerificationTest.gameLibraries()) {
            var launch = game.loadClass("net.minecraft.launchwrapper.Launch");
            launch.getField("blackboard").set(null, new HashMap<>(Map.of("fml.deobfuscatedEnvironment", false)));
            var patcher = new DeobfuscationPatcher.TransformerPatcher();
            var t = new TestClassLoader(game)
                    .define(patcher.patch(game, classBytes(game, patcher.targetInternalName())))
                    .getConstructor()
                    .newInstance();
            var run = t.getClass().getMethod("transform", String.class, String.class, byte[].class);
            var remapperClass =
                    game.loadClass("net.minecraftforge.fml.common.asm.transformers.deobf.FMLDeobfuscatingRemapper");
            var remapper = remapperClass.getField("INSTANCE").get(null);
            @SuppressWarnings("unchecked")
            var names = (Map<String, String>) game.loadClass("com.google.common.collect.HashBiMap")
                    .getMethod("create")
                    .invoke(null);
            names.put("obf/Child", "mapped/Child");
            names.put("obf/Parent", "mapped/Parent");
            var methods = new HashMap<String, Map<String, String>>();
            var fields = new HashMap<String, Map<String, String>>();
            for (String base : List.of("Left", "Right")) {
                methods.put(base, Map.of("a()V", "from" + base));
                fields.put(base, Map.of());
            }
            setField(remapperClass, remapper, "classNameBiMap", names);
            setField(remapperClass, remapper, "rawMethodMaps", new HashMap<>());
            setField(remapperClass, remapper, "rawFieldMaps", new HashMap<>());
            setField(remapperClass, remapper, "methodNameMaps", methods);
            setField(remapperClass, remapper, "fieldNameMaps", fields);
            DeobfRuntimeHelper.onSetup(remapper, names, Map.of(), Map.of(), methods, fields);
            byte[] child = hierarchyClass("obf/Child", "obf/Parent");
            for (String base : List.of("Left", "Right")) {
                run.invoke(t, "obf.Parent", "mapped.Parent", hierarchyClass("obf/Parent", base));
                var result = readClass((byte[]) run.invoke(t, "obf.Child", "mapped.Child", child));
                assertEquals("from" + base, result.methods.getFirst().name);
                assertEquals("mapped/Child", result.name);
            }
            names.clear();
            DeobfRuntimeHelper.onSetup(remapper, names, Map.of(), Map.of(), methods, fields);
            assertEquals("obf/Child", readClass((byte[]) run.invoke(t, "obf.Child", "obf.Child", child)).name);
        } finally {
            DeobfRuntimeHelper.onSetup(null, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    @Test
    void emptySetupDisablesTheOldMappingState() {
        byte[] bytes = namedClass("example/Safe", "value");
        DeobfRuntimeHelper.onSetup(null, Map.of("a", "mapped/A"), Map.of(), Map.of(), Map.of(), Map.of());
        assertTrue(DeobfRuntimeHelper.canSkipDeobf("example.Safe", bytes, false));
        DeobfRuntimeHelper.recordSuperHeader("example/Safe", "java/lang/Object", new String[0]);
        DeobfRuntimeHelper.onSetup(null, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        assertFalse(DeobfRuntimeHelper.canSkipDeobf("example.Safe", bytes, false));
        assertNull(DeobfRuntimeHelper.getCachedSuperHeader("example/Safe"));
    }

    private static byte[] hierarchyClass(String name, String parent) {
        var cw = new ClassWriter(0);
        cw.visit(V1_8, ACC_PUBLIC | ACC_ABSTRACT, name, null, parent, null);
        cw.visitMethod(ACC_PUBLIC | ACC_ABSTRACT, "a", "()V", null, null).visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static ClassNode readClass(byte[] bytes) {
        var cn = new ClassNode();
        new ClassReader(bytes).accept(cn, 0);
        return cn;
    }

    private static byte[] atTargetClass(int f1Access, int f2Access) {
        var cw = new ClassWriter(0);
        cw.visit(V1_8, ACC_PUBLIC, "example/AtTarget", null, "java/lang/Object", null);
        cw.visitField(f1Access, "f1", "I", null, null).visitEnd();
        cw.visitField(f2Access, "f2", "I", null, null).visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] subscriberClass(int clsAccess, int methodAccess) {
        return subscriberClass(clsAccess, methodAccess, false);
    }

    private static byte[] subscriberClass(int clsAccess, int methodAccess, boolean usesStack) {
        var cw = new ClassWriter(0);
        cw.visit(V1_8, clsAccess, "example/SubTarget", null, "java/lang/Object", null);
        var mv = cw.visitMethod(methodAccess, "onEvent", "()V", null, null);
        mv.visitAnnotation("Lnet/minecraftforge/fml/common/eventhandler/SubscribeEvent;", true)
                .visitEnd();
        mv.visitCode();
        mv.visitInsn(usesStack ? ICONST_0 : NOP);
        mv.visitInsn(usesStack ? POP : NOP);
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static int classAccess(byte[] bytes) {
        return readClass(bytes).access;
    }

    private static int fieldAccess(byte[] bytes, String name) {
        return readClass(bytes).fields.stream()
                .filter(f -> name.equals(f.name))
                .findFirst()
                .orElseThrow()
                .access;
    }

    private static int methodAccess(byte[] bytes, String name) {
        return readClass(bytes).methods.stream()
                .filter(m -> name.equals(m.name))
                .findFirst()
                .orElseThrow()
                .access;
    }

    private static void setField(Class<?> cls, Object target, String name, Object value) throws Exception {
        var f = cls.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static byte[] source(String field) {
        return namedClass("paulscode/sound/Source", field);
    }

    private static byte[] namedClass(String internalName, String field) {
        var cw = new ClassWriter(0);
        cw.visit(V1_8, ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        cw.visitField(ACC_PUBLIC, field, "B", null, null).visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] classBytes(ClassLoader loader, String name) throws Exception {
        try (var in = loader.getResourceAsStream(name + ".class")) {
            assertNotNull(in);
            return in.readAllBytes();
        }
    }
}
