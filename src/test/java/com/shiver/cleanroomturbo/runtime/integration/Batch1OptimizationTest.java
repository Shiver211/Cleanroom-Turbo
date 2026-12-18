package com.shiver.cleanroomturbo.runtime.integration;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.shiver.cleanroomturbo.agent.TurboClassFileTransformer;
import com.shiver.cleanroomturbo.patch.forge.ForgeRegistryPatcher;
import com.shiver.cleanroomturbo.patch.resource.ResourcePackPatcher;
import com.shiver.cleanroomturbo.runtime.bytecode.ClassFileScanner;
import com.shiver.cleanroomturbo.runtime.bytecode.DeobfRuntimeHelper;
import com.shiver.cleanroomturbo.runtime.bytecode.TransformerRuntimeHelper;
import com.shiver.cleanroomturbo.runtime.forge.ForgeRegistryRuntimeHelper;
import com.shiver.cleanroomturbo.runtime.resource.ResourcePackRuntimeHelper;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.util.CheckClassAdapter;

class Batch1OptimizationTest implements Opcodes {

    // ===== ForgeRegistryRuntimeHelper tests =====

    private static final class ValueKey {
        final String name;

        ValueKey(String name) {
            this.name = name;
        }

        @Override
        public boolean equals(Object o) {
            return (o instanceof ValueKey vk) && Objects.equals(name, vk.name);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(name);
        }
    }

    @Test
    void forgeRegistrySnapshotPreservesOrderAndHandlesHolesAndEquals() {
        Map<Integer, ValueKey> ids = new HashMap<>();
        BitSet avail = new BitSet();

        ValueKey a = new ValueKey("alpha");
        ValueKey b = new ValueKey("beta");
        ValueKey c = new ValueKey("gamma");

        ids.put(0, a);
        avail.set(0);
        // Simulate a removed entry: bit set in availabilityMap, absent in ids
        avail.set(3);
        ids.put(5, b);
        avail.set(5);
        ids.put(42, c);
        avail.set(42);

        Object[] unfrozen = ForgeRegistryRuntimeHelper.buildValuesSnapshot(ids, avail);
        assertArrayEquals(new Object[] {a, b, c}, unfrozen);

        List<Object> iterated = new ArrayList<>();
        Iterator<Object> it = ForgeRegistryRuntimeHelper.arrayIterator(unfrozen);
        while (it.hasNext()) {
            iterated.add(it.next());
        }
        assertEquals(List.of(a, b, c), iterated);
        assertNull(it.next(), "Exhausted iterator should match ForgeRegistry$1 returning null");

        ForgeRegistryRuntimeHelper.Snapshot snap = ForgeRegistryRuntimeHelper.buildFrozenSnapshot(ids, avail);
        assertArrayEquals(new Object[] {a, b, c}, snap.values);
        assertSame(a, snap.getByIdOrFallback(0));
        assertNull(snap.getByIdOrFallback(3));
        assertSame(b, snap.getByIdOrFallback(5));
        assertSame(c, snap.getByIdOrFallback(42));
        assertNull(snap.getByIdOrFallback(-1));
        assertNull(snap.getByIdOrFallback(999));

        assertEquals(0, snap.getId(a));
        assertEquals(5, snap.getId(new ValueKey("beta")), "getId must preserve equals() semantics");
        assertEquals(42, snap.getId(c));
        assertEquals(-1, snap.getId(new ValueKey("missing")));
        assertEquals(-1, snap.getId(null));
    }

    @Test
    void forgeRegistrySparseIdsUsesFallbackSentinel() {
        Map<Integer, String> ids = new HashMap<>();
        BitSet avail = new BitSet();
        ids.put(500_000, "far");
        avail.set(500_000);

        ForgeRegistryRuntimeHelper.Snapshot snap = ForgeRegistryRuntimeHelper.buildFrozenSnapshot(ids, avail);
        assertSame(ForgeRegistryRuntimeHelper.FALLBACK_SENTINEL, snap.getByIdOrFallback(500_000));
        assertEquals(500_000, snap.getId("far"));
    }

    @Test
    void forgeRegistryPatcherInvalidatesOnGroovyScriptDirectBiMapMutations() throws Exception {
        byte[] entryIface = buildStubInterface("net/minecraftforge/registries/IForgeRegistryEntry");
        byte[] biMapIface = buildStubBiMapInterface();
        byte[] biMapImpl = buildStubBiMapImpl();
        byte[] synthReg = buildSyntheticForgeRegistryWithGroovyScriptMethods(false);

        ClassLoader stubLoader = new ClassLoader(getClass().getClassLoader()) {
            private final Map<String, byte[]> defs = Map.of(
                    "net.minecraftforge.registries.IForgeRegistryEntry", entryIface,
                    "com.google.common.collect.BiMap", biMapIface,
                    "com.google.common.collect.SimpleStubBiMap", biMapImpl);

            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] b = defs.get(name);
                if (b != null) {
                    return defineClass(name, b, 0, b.length);
                }
                return super.findClass(name);
            }
        };

        byte[] patchedReg = new ForgeRegistryPatcher().patch(stubLoader, synthReg);
        assertNotNull(patchedReg, "ForgeRegistryPatcher should patch GroovyScript-style ForgeRegistry");

        StringWriter sw = new StringWriter();
        CheckClassAdapter.verify(new ClassReader(patchedReg), stubLoader, false, new PrintWriter(sw));
        assertTrue(
                sw.toString().isEmpty() || !sw.toString().contains("Error"),
                "Verification failure in patched synthetic ForgeRegistry:\n" + sw);

        ClassLoader runtimeLoader = new ClassLoader(stubLoader) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if ("net.minecraftforge.registries.ForgeRegistry".equals(name)) {
                    return defineClass(name, patchedReg, 0, patchedReg.length);
                }
                return super.findClass(name);
            }
        };

        Class<?> entryClass = runtimeLoader.loadClass("net.minecraftforge.registries.IForgeRegistryEntry");
        Class<?> regClass = runtimeLoader.loadClass("net.minecraftforge.registries.ForgeRegistry");
        Object reg = regClass.getDeclaredConstructor().newInstance();

        Object entry1 = newEntryProxy(runtimeLoader, entryClass, "entry1");
        Object old7 = newEntryProxy(runtimeLoader, entryClass, "old7");
        Object dummy7 = newEntryProxy(runtimeLoader, entryClass, "dummy7");
        Object forced7 = newEntryProxy(runtimeLoader, entryClass, "forced7");

        var add3 = regClass.getDeclaredMethod("add", int.class, entryClass, String.class);
        var freeze = regClass.getDeclaredMethod("freeze");
        var iterator = regClass.getDeclaredMethod("iterator");
        var getRaw = regClass.getDeclaredMethod("getRaw", int.class);
        var getID = regClass.getDeclaredMethod("getID", entryClass);
        var putDummy = regClass.getDeclaredMethod("groovyScript$putDummy", entryClass, int.class);
        var forceAdd = regClass.getDeclaredMethod("groovyScript$forceAdd", entryClass, int.class);
        var removeDummy = regClass.getDeclaredMethod("groovyScript$removeDummy", entryClass, int.class);

        add3.invoke(reg, 1, entry1, null);
        add3.invoke(reg, 7, old7, null);

        // 1. Warm unfrozen iterator cache, then replace via groovyScript$putDummy
        assertEquals(List.of(entry1, old7), drainIterator((Iterator<?>) iterator.invoke(reg)));
        putDummy.invoke(reg, dummy7, 7);
        assertEquals(
                List.of(entry1, dummy7),
                drainIterator((Iterator<?>) iterator.invoke(reg)),
                "Unfrozen iterator() must reflect groovyScript$putDummy replacement");

        // 2. Freeze registry and warm frozen snapshot cache
        freeze.invoke(reg);
        assertEquals(List.of(entry1, dummy7), drainIterator((Iterator<?>) iterator.invoke(reg)));
        assertSame(dummy7, getRaw.invoke(reg, 7));
        assertEquals(7, getID.invoke(reg, dummy7));

        // 3. While FROZEN, mutate directly via groovyScript$forceAdd (same path GroovyScript uses on FROZEN/VANILLA)
        forceAdd.invoke(reg, forced7, 7);
        assertEquals(
                List.of(entry1, forced7),
                drainIterator((Iterator<?>) iterator.invoke(reg)),
                "Frozen iterator() must reflect groovyScript$forceAdd replacement");
        assertSame(
                forced7, getRaw.invoke(reg, 7), "Frozen getRaw(7) must return new entry after groovyScript$forceAdd");
        assertEquals(7, getID.invoke(reg, forced7), "Frozen getID(newEntry) must return 7, not -1");
        assertEquals(-1, getID.invoke(reg, dummy7), "Frozen getID(oldEntry) must return -1 after replacement");

        // 4. While FROZEN, remove via groovyScript$removeDummy (ids.inverse().remove + availabilityMap.clear)
        removeDummy.invoke(reg, forced7, 7);
        assertEquals(List.of(entry1), drainIterator((Iterator<?>) iterator.invoke(reg)));
        assertNull(getRaw.invoke(reg, 7));
        assertEquals(-1, getID.invoke(reg, forced7));

        // 5. Fail-safe: if an @Accessor exposes `ids` directly, ForgeRegistryPatcher skips caching
        byte[] withAccessor = buildSyntheticForgeRegistryWithGroovyScriptMethods(true);
        assertNull(
                new ForgeRegistryPatcher().patch(stubLoader, withAccessor),
                "ForgeRegistryPatcher must skip caching when an escaping @Accessor exposes ids");
    }

    private static Object newEntryProxy(ClassLoader loader, Class<?> entryClass, String label) {
        return Proxy.newProxyInstance(loader, new Class<?>[] {entryClass}, (proxy, method, args) -> {
            return switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> label;
                default -> null;
            };
        });
    }

    private static List<Object> drainIterator(Iterator<?> it) {
        List<Object> out = new ArrayList<>();
        while (it.hasNext()) {
            out.add(it.next());
        }
        return out;
    }

    private static byte[] buildStubInterface(String internalName) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(V1_8, ACC_PUBLIC | ACC_ABSTRACT | ACC_INTERFACE, internalName, null, "java/lang/Object", null);
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildStubBiMapInterface() {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(
                V1_8,
                ACC_PUBLIC | ACC_ABSTRACT | ACC_INTERFACE,
                "com/google/common/collect/BiMap",
                null,
                "java/lang/Object",
                new String[] {"java/util/Map"});
        cw.visitMethod(
                        ACC_PUBLIC | ACC_ABSTRACT,
                        "forcePut",
                        "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                        null,
                        null)
                .visitEnd();
        cw.visitMethod(ACC_PUBLIC | ACC_ABSTRACT, "inverse", "()Lcom/google/common/collect/BiMap;", null, null)
                .visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildStubBiMapImpl() {
        // Simple HashMap-backed BiMap with inverse() supporting put/forcePut/remove/get
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        String name = "com/google/common/collect/SimpleStubBiMap";
        cw.visit(V1_8, ACC_PUBLIC, name, null, "java/util/HashMap", new String[] {"com/google/common/collect/BiMap"});
        cw.visitField(ACC_PRIVATE, "inv", "L" + name + ";", null, null).visitEnd();

        MethodVisitor init = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(ALOAD, 0);
        init.visitMethodInsn(INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false);
        init.visitVarInsn(ALOAD, 0);
        init.visitTypeInsn(NEW, name);
        init.visitInsn(DUP);
        init.visitVarInsn(ALOAD, 0);
        init.visitMethodInsn(INVOKESPECIAL, name, "<init>", "(L" + name + ";)V", false);
        init.visitFieldInsn(PUTFIELD, name, "inv", "L" + name + ";");
        init.visitInsn(RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        MethodVisitor initInv = cw.visitMethod(ACC_PRIVATE, "<init>", "(L" + name + ";)V", null, null);
        initInv.visitCode();
        initInv.visitVarInsn(ALOAD, 0);
        initInv.visitMethodInsn(INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false);
        initInv.visitVarInsn(ALOAD, 0);
        initInv.visitVarInsn(ALOAD, 1);
        initInv.visitFieldInsn(PUTFIELD, name, "inv", "L" + name + ";");
        initInv.visitInsn(RETURN);
        initInv.visitMaxs(0, 0);
        initInv.visitEnd();

        MethodVisitor inv = cw.visitMethod(ACC_PUBLIC, "inverse", "()Lcom/google/common/collect/BiMap;", null, null);
        inv.visitCode();
        inv.visitVarInsn(ALOAD, 0);
        inv.visitFieldInsn(GETFIELD, name, "inv", "L" + name + ";");
        inv.visitInsn(ARETURN);
        inv.visitMaxs(0, 0);
        inv.visitEnd();

        // put(k, v): remove old value mapping from inv, store k->v and v->k
        MethodVisitor put = cw.visitMethod(
                ACC_PUBLIC, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        put.visitCode();
        put.visitVarInsn(ALOAD, 0);
        put.visitVarInsn(ALOAD, 1);
        put.visitVarInsn(ALOAD, 2);
        put.visitMethodInsn(
                INVOKESPECIAL,
                "java/util/HashMap",
                "put",
                "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                false);
        put.visitVarInsn(ASTORE, 3);
        put.visitVarInsn(ALOAD, 3);
        Label noOld = new Label();
        put.visitJumpInsn(IFNULL, noOld);
        put.visitVarInsn(ALOAD, 0);
        put.visitFieldInsn(GETFIELD, name, "inv", "L" + name + ";");
        put.visitVarInsn(ALOAD, 3);
        put.visitMethodInsn(
                INVOKESPECIAL, "java/util/HashMap", "remove", "(Ljava/lang/Object;)Ljava/lang/Object;", false);
        put.visitInsn(POP);
        put.visitLabel(noOld);
        put.visitVarInsn(ALOAD, 0);
        put.visitFieldInsn(GETFIELD, name, "inv", "L" + name + ";");
        put.visitVarInsn(ALOAD, 2);
        put.visitVarInsn(ALOAD, 1);
        put.visitMethodInsn(
                INVOKESPECIAL,
                "java/util/HashMap",
                "put",
                "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                false);
        put.visitInsn(POP);
        put.visitVarInsn(ALOAD, 3);
        put.visitInsn(ARETURN);
        put.visitMaxs(0, 0);
        put.visitEnd();

        MethodVisitor forcePut = cw.visitMethod(
                ACC_PUBLIC, "forcePut", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        forcePut.visitCode();
        forcePut.visitVarInsn(ALOAD, 0);
        forcePut.visitVarInsn(ALOAD, 1);
        forcePut.visitVarInsn(ALOAD, 2);
        forcePut.visitMethodInsn(
                INVOKEVIRTUAL, name, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false);
        forcePut.visitInsn(ARETURN);
        forcePut.visitMaxs(0, 0);
        forcePut.visitEnd();

        MethodVisitor remove =
                cw.visitMethod(ACC_PUBLIC, "remove", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        remove.visitCode();
        remove.visitVarInsn(ALOAD, 0);
        remove.visitVarInsn(ALOAD, 1);
        remove.visitMethodInsn(
                INVOKESPECIAL, "java/util/HashMap", "remove", "(Ljava/lang/Object;)Ljava/lang/Object;", false);
        remove.visitVarInsn(ASTORE, 2);
        remove.visitVarInsn(ALOAD, 2);
        Label remNull = new Label();
        remove.visitJumpInsn(IFNULL, remNull);
        remove.visitVarInsn(ALOAD, 0);
        remove.visitFieldInsn(GETFIELD, name, "inv", "L" + name + ";");
        remove.visitVarInsn(ALOAD, 2);
        remove.visitMethodInsn(
                INVOKESPECIAL, "java/util/HashMap", "remove", "(Ljava/lang/Object;)Ljava/lang/Object;", false);
        remove.visitInsn(POP);
        remove.visitLabel(remNull);
        remove.visitVarInsn(ALOAD, 2);
        remove.visitInsn(ARETURN);
        remove.visitMaxs(0, 0);
        remove.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSyntheticForgeRegistryWithGroovyScriptMethods(boolean includeEscapingAccessor) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        String target = ForgeRegistryPatcher.TARGET;
        String entry = "net/minecraftforge/registries/IForgeRegistryEntry";
        String entryDesc = "L" + entry + ";";

        cw.visit(V1_8, ACC_PUBLIC, target, null, "java/lang/Object", null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "ids", "Lcom/google/common/collect/BiMap;", null, null)
                .visitEnd();
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "availabilityMap", "Ljava/util/BitSet;", null, null)
                .visitEnd();
        cw.visitField(ACC_PRIVATE, "defaultValue", entryDesc, null, null).visitEnd();
        cw.visitField(0, "isFrozen", "Z", null, null).visitEnd();

        MethodVisitor init = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(ALOAD, 0);
        init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitVarInsn(ALOAD, 0);
        init.visitTypeInsn(NEW, "com/google/common/collect/SimpleStubBiMap");
        init.visitInsn(DUP);
        init.visitMethodInsn(INVOKESPECIAL, "com/google/common/collect/SimpleStubBiMap", "<init>", "()V", false);
        init.visitFieldInsn(PUTFIELD, target, "ids", "Lcom/google/common/collect/BiMap;");
        init.visitVarInsn(ALOAD, 0);
        init.visitTypeInsn(NEW, "java/util/BitSet");
        init.visitInsn(DUP);
        init.visitMethodInsn(INVOKESPECIAL, "java/util/BitSet", "<init>", "()V", false);
        init.visitFieldInsn(PUTFIELD, target, "availabilityMap", "Ljava/util/BitSet;");
        init.visitInsn(RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        // iterator() placeholder (replaced by patcher)
        MethodVisitor iter = cw.visitMethod(ACC_PUBLIC, "iterator", "()Ljava/util/Iterator;", null, null);
        iter.visitCode();
        iter.visitMethodInsn(INVOKESTATIC, "java/util/Collections", "emptyIterator", "()Ljava/util/Iterator;", false);
        iter.visitInsn(ARETURN);
        iter.visitMaxs(0, 0);
        iter.visitEnd();

        // getID / getIDRaw / getValue(int) / getRaw(int)
        for (String mName : List.of("getID", "getIDRaw")) {
            MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, mName, "(" + entryDesc + ")I", null, null);
            mv.visitCode();
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, target, "ids", "Lcom/google/common/collect/BiMap;");
            mv.visitMethodInsn(
                    INVOKEINTERFACE,
                    "com/google/common/collect/BiMap",
                    "inverse",
                    "()Lcom/google/common/collect/BiMap;",
                    true);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitMethodInsn(
                    INVOKEINTERFACE,
                    "com/google/common/collect/BiMap",
                    "get",
                    "(Ljava/lang/Object;)Ljava/lang/Object;",
                    true);
            mv.visitTypeInsn(CHECKCAST, "java/lang/Integer");
            mv.visitVarInsn(ASTORE, 2);
            mv.visitVarInsn(ALOAD, 2);
            Label nonNull = new Label();
            mv.visitJumpInsn(IFNONNULL, nonNull);
            mv.visitInsn(ICONST_M1);
            mv.visitInsn(IRETURN);
            mv.visitLabel(nonNull);
            mv.visitVarInsn(ALOAD, 2);
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false);
            mv.visitInsn(IRETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }
        for (String mName : List.of("getValue", "getRaw")) {
            MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, mName, "(I)" + entryDesc, null, null);
            mv.visitCode();
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, target, "ids", "Lcom/google/common/collect/BiMap;");
            mv.visitVarInsn(ILOAD, 1);
            mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
            mv.visitMethodInsn(
                    INVOKEINTERFACE,
                    "com/google/common/collect/BiMap",
                    "get",
                    "(Ljava/lang/Object;)Ljava/lang/Object;",
                    true);
            mv.visitTypeInsn(CHECKCAST, entry);
            mv.visitInsn(ARETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }

        // add(int, V, String)
        MethodVisitor add = cw.visitMethod(ACC_PUBLIC, "add", "(I" + entryDesc + "Ljava/lang/String;)I", null, null);
        add.visitCode();
        add.visitVarInsn(ALOAD, 0);
        add.visitFieldInsn(GETFIELD, target, "ids", "Lcom/google/common/collect/BiMap;");
        add.visitVarInsn(ILOAD, 1);
        add.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
        add.visitVarInsn(ALOAD, 2);
        add.visitMethodInsn(
                INVOKEINTERFACE,
                "com/google/common/collect/BiMap",
                "put",
                "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                true);
        add.visitInsn(POP);
        add.visitVarInsn(ALOAD, 0);
        add.visitFieldInsn(GETFIELD, target, "availabilityMap", "Ljava/util/BitSet;");
        add.visitVarInsn(ILOAD, 1);
        add.visitMethodInsn(INVOKEVIRTUAL, "java/util/BitSet", "set", "(I)V", false);
        add.visitVarInsn(ILOAD, 1);
        add.visitInsn(IRETURN);
        add.visitMaxs(0, 0);
        add.visitEnd();

        // freeze()
        MethodVisitor freeze = cw.visitMethod(ACC_PUBLIC, "freeze", "()V", null, null);
        freeze.visitCode();
        freeze.visitVarInsn(ALOAD, 0);
        freeze.visitInsn(ICONST_1);
        freeze.visitFieldInsn(PUTFIELD, target, "isFrozen", "Z");
        freeze.visitInsn(RETURN);
        freeze.visitMaxs(0, 0);
        freeze.visitEnd();

        // GroovyScript's groovyScript$putDummy -> directly calls ids.put(id, dummy)
        MethodVisitor putDummy =
                cw.visitMethod(ACC_PUBLIC, "groovyScript$putDummy", "(" + entryDesc + "I)V", null, null);
        putDummy.visitCode();
        putDummy.visitVarInsn(ALOAD, 0);
        putDummy.visitFieldInsn(GETFIELD, target, "ids", "Lcom/google/common/collect/BiMap;");
        putDummy.visitVarInsn(ILOAD, 2);
        putDummy.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
        putDummy.visitVarInsn(ALOAD, 1);
        putDummy.visitMethodInsn(
                INVOKEINTERFACE,
                "com/google/common/collect/BiMap",
                "put",
                "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                true);
        putDummy.visitInsn(POP);
        putDummy.visitInsn(RETURN);
        putDummy.visitMaxs(0, 0);
        putDummy.visitEnd();

        // GroovyScript's groovyScript$forceAdd -> directly calls ids.forcePut(id, val) + availabilityMap.set(id)
        MethodVisitor forceAdd =
                cw.visitMethod(ACC_PUBLIC, "groovyScript$forceAdd", "(" + entryDesc + "I)V", null, null);
        forceAdd.visitCode();
        forceAdd.visitVarInsn(ALOAD, 0);
        forceAdd.visitFieldInsn(GETFIELD, target, "ids", "Lcom/google/common/collect/BiMap;");
        forceAdd.visitVarInsn(ILOAD, 2);
        forceAdd.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
        forceAdd.visitVarInsn(ALOAD, 1);
        forceAdd.visitMethodInsn(
                INVOKEINTERFACE,
                "com/google/common/collect/BiMap",
                "forcePut",
                "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                true);
        forceAdd.visitInsn(POP);
        forceAdd.visitVarInsn(ALOAD, 0);
        forceAdd.visitFieldInsn(GETFIELD, target, "availabilityMap", "Ljava/util/BitSet;");
        forceAdd.visitVarInsn(ILOAD, 2);
        forceAdd.visitMethodInsn(INVOKEVIRTUAL, "java/util/BitSet", "set", "(I)V", false);
        forceAdd.visitInsn(RETURN);
        forceAdd.visitMaxs(0, 0);
        forceAdd.visitEnd();

        // GroovyScript's groovyScript$removeDummy -> ids.inverse().remove(entry) + availabilityMap.clear(id)
        MethodVisitor remDummy =
                cw.visitMethod(ACC_PUBLIC, "groovyScript$removeDummy", "(" + entryDesc + "I)V", null, null);
        remDummy.visitCode();
        remDummy.visitVarInsn(ALOAD, 0);
        remDummy.visitFieldInsn(GETFIELD, target, "ids", "Lcom/google/common/collect/BiMap;");
        remDummy.visitMethodInsn(
                INVOKEINTERFACE,
                "com/google/common/collect/BiMap",
                "inverse",
                "()Lcom/google/common/collect/BiMap;",
                true);
        remDummy.visitVarInsn(ALOAD, 1);
        remDummy.visitMethodInsn(
                INVOKEINTERFACE,
                "com/google/common/collect/BiMap",
                "remove",
                "(Ljava/lang/Object;)Ljava/lang/Object;",
                true);
        remDummy.visitInsn(POP);
        remDummy.visitVarInsn(ALOAD, 0);
        remDummy.visitFieldInsn(GETFIELD, target, "availabilityMap", "Ljava/util/BitSet;");
        remDummy.visitVarInsn(ILOAD, 2);
        remDummy.visitMethodInsn(INVOKEVIRTUAL, "java/util/BitSet", "clear", "(I)V", false);
        remDummy.visitInsn(RETURN);
        remDummy.visitMaxs(0, 0);
        remDummy.visitEnd();

        if (includeEscapingAccessor) {
            MethodVisitor acc = cw.visitMethod(ACC_PUBLIC, "getIds", "()Lcom/google/common/collect/BiMap;", null, null);
            acc.visitCode();
            acc.visitVarInsn(ALOAD, 0);
            acc.visitFieldInsn(GETFIELD, target, "ids", "Lcom/google/common/collect/BiMap;");
            acc.visitInsn(ARETURN);
            acc.visitMaxs(0, 0);
            acc.visitEnd();
        }

        cw.visitEnd();
        return cw.toByteArray();
    }

    // ===== ResourcePackRuntimeHelper & ResourcePackPatcher tests =====

    @Test
    void resourcePackHelpersBehaveIdenticallyToVanilla(@TempDir Path tempDir) throws Exception {
        FileNotFoundException ex = ResourcePackRuntimeHelper.missingResource("minecraft:textures/missing.png");
        assertNotNull(ex);
        assertEquals("minecraft:textures/missing.png", ex.getMessage());
        assertEquals(0, ex.getStackTrace().length, "FastFileNotFoundException should skip stack trace capture");

        assertEquals(
                "assets/minecraft/textures/stone.png",
                ResourcePackRuntimeHelper.locationToName("minecraft", "textures/stone.png"));

        File zipFilePath = tempDir.resolve("pack.zip").toFile();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFilePath))) {
            zos.putNextEntry(new ZipEntry("assets/"));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("assets/modid/models/"));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("assets/modid/models/block.json"));
            zos.write("{}".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        try (ZipFile zf = new ZipFile(zipFilePath)) {
            Set<String> idx = ResourcePackRuntimeHelper.buildEntrySet(zf);
            assertNotNull(idx);
            assertNotNull(ResourcePackRuntimeHelper.probeEntry(idx, zf, "assets/modid/models/block.json"));
            assertNotNull(ResourcePackRuntimeHelper.probeEntry(idx, zf, "assets/modid/models/"));
            assertNotNull(
                    ResourcePackRuntimeHelper.probeEntry(idx, zf, "assets/modid/models"),
                    "Directory entry without trailing slash must match ZipFile.getEntry semantics");
            assertNull(ResourcePackRuntimeHelper.probeEntry(idx, zf, "assets/modid/models/nope.json"));

            assertNotNull(ResourcePackRuntimeHelper.getEntryFast(idx, zf, "assets/modid/models/block.json"));
            assertNull(ResourcePackRuntimeHelper.getEntryFast(idx, zf, "assets/modid/models/nope.json"));
            assertThrows(NullPointerException.class, () -> ResourcePackRuntimeHelper.probeEntry(idx, zf, null));
            assertThrows(NullPointerException.class, () -> ResourcePackRuntimeHelper.getEntryFast(idx, zf, null));
        }
    }

    @Test
    void resourcePackPatchersVerifyCleanlyOnSyntheticMinecraftClasses() {
        TurboClassFileTransformer transformer = new TurboClassFileTransformer();

        byte[] fallbackBytes = buildSyntheticFallbackResourceManager();
        byte[] patchedFallback = transformer.transform(
                getClass().getClassLoader(), ResourcePackPatcher.TARGET_FALLBACK_RM, null, null, fallbackBytes);
        assertNotNull(patchedFallback);
        verifyBytecode(patchedFallback, "FallbackResourceManager");

        byte[] abstractRpBytes = buildSyntheticAbstractResourcePack();
        byte[] patchedAbstractRp = transformer.transform(
                getClass().getClassLoader(), ResourcePackPatcher.TARGET_ABSTRACT_RP, null, null, abstractRpBytes);
        assertNotNull(patchedAbstractRp);
        verifyBytecode(patchedAbstractRp, "AbstractResourcePack");

        byte[] fileRpBytes = buildSyntheticFileResourcePack();
        byte[] patchedFileRp = transformer.transform(
                getClass().getClassLoader(), ResourcePackPatcher.TARGET_FILE_RP, null, null, fileRpBytes);
        assertNotNull(patchedFileRp);
        verifyBytecode(patchedFileRp, "FileResourcePack");

        byte[] folderRpBytes = buildSyntheticFolderResourcePack();
        byte[] patchedFolderRp = transformer.transform(
                getClass().getClassLoader(), ResourcePackPatcher.TARGET_FOLDER_RP, null, null, folderRpBytes);
        assertNotNull(patchedFolderRp);
        verifyBytecode(patchedFolderRp, "FolderResourcePack");
    }

    @Test
    void folderResourcePackPathValidationCacheMatchesVanillaAndHandlesChanges(@TempDir Path tempDir) throws Exception {
        ResourcePackRuntimeHelper.clearFolderPathCache();
        Path texturesDir = Files.createDirectories(tempDir.resolve("assets/modid/textures"));
        Path stone = Files.writeString(texturesDir.resolve("stone.png"), "png");
        Path mixed = Files.writeString(texturesDir.resolve("MixedCase.png"), "png");
        Path outside = Files.writeString(tempDir.resolve("outside.txt"), "secret");
        // Backdate directory mtime so the snapshot enters FOLDER_DIR_CACHE cleanly instead of racy-mtime fallback.
        Files.setLastModifiedTime(texturesDir, FileTime.from(Instant.now().minusSeconds(5)));

        assertTrue(ResourcePackRuntimeHelper.validateFolderPath(stone.toFile(), "assets/modid/textures/stone.png"));
        // Repeated lookup hits directory cache cleanly.
        assertTrue(ResourcePackRuntimeHelper.validateFolderPath(stone.toFile(), "assets/modid/textures/stone.png"));
        assertTrue(ResourcePackRuntimeHelper.validateFolderPath(mixed.toFile(), "assets/modid/textures/MixedCase.png"));

        // Case mismatch must be rejected on case-insensitive OSes (Windows) identically to File.getCanonicalPath().
        boolean onWindows =
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (onWindows) {
            assertFalse(ResourcePackRuntimeHelper.validateFolderPath(
                    new File(texturesDir.toFile(), "mixedcase.png"), "assets/modid/textures/mixedcase.png"));
            assertFalse(ResourcePackRuntimeHelper.validateFolderPath(
                    new File(texturesDir.toFile(), "STONE.PNG"), "assets/modid/textures/STONE.PNG"));
            // Wrong directory casing must also be rejected.
            assertFalse(ResourcePackRuntimeHelper.validateFolderPath(
                    new File(tempDir.toFile(), "assets/MODID/textures/stone.png"), "assets/MODID/textures/stone.png"));

            // Case-only rename in an ALREADY CACHED directory (stone.png -> Stone.png) must invalidate cache.
            Path renamedStone = texturesDir.resolve("Stone.png");
            assertTrue(stone.toFile().renameTo(renamedStone.toFile()));
            assertFalse(
                    ResourcePackRuntimeHelper.validateFolderPath(stone.toFile(), "assets/modid/textures/stone.png"),
                    "Cached directory must reject old spelling after case-only rename");
            assertTrue(ResourcePackRuntimeHelper.validateFolderPath(
                    renamedStone.toFile(), "assets/modid/textures/Stone.png"));

            // Immediate case-only rename inside a brand-new (racy-mtime) directory must also reject old spelling.
            Path freshDir = Files.createDirectories(tempDir.resolve("assets/modid/fresh"));
            Path freshLower = Files.writeString(freshDir.resolve("brick.png"), "png");
            assertTrue(
                    ResourcePackRuntimeHelper.validateFolderPath(freshLower.toFile(), "assets/modid/fresh/brick.png"));
            Path freshUpper = freshDir.resolve("Brick.png");
            assertTrue(freshLower.toFile().renameTo(freshUpper.toFile()));
            assertFalse(
                    ResourcePackRuntimeHelper.validateFolderPath(freshLower.toFile(), "assets/modid/fresh/brick.png"),
                    "Fresh directory must reject old spelling after immediate case-only rename");
            assertTrue(
                    ResourcePackRuntimeHelper.validateFolderPath(freshUpper.toFile(), "assets/modid/fresh/Brick.png"));
        }

        // Path traversal must fall back and be rejected identically to vanilla validatePath.
        assertFalse(ResourcePackRuntimeHelper.validateFolderPath(
                new File(texturesDir.toFile(), "../../../outside.txt"), "../../../outside.txt"));
        assertTrue(outside.toFile().isFile());

        // Newly added file after directory snapshot must still validate as true and refresh cache.
        Path added = Files.writeString(texturesDir.resolve("added_later.png"), "new");
        assertTrue(
                ResourcePackRuntimeHelper.validateFolderPath(added.toFile(), "assets/modid/textures/added_later.png"));
        assertTrue(
                ResourcePackRuntimeHelper.validateFolderPath(added.toFile(), "assets/modid/textures/added_later.png"));

        ResourcePackRuntimeHelper.clearFolderPathCache();
        assertTrue(
                ResourcePackRuntimeHelper.validateFolderPath(added.toFile(), "assets/modid/textures/added_later.png"));
    }

    // ===== ClassFileScanner / BytePatternMatcher / TransformerRuntimeHelper tests =====

    @Test
    void constantPoolScanRangeAndFastSuperHeaderCacheWork() {
        byte[] classWithPatternOnlyInCode = buildSimpleClass("com/example/PlainWidget", "java/lang/Object", false);
        int cpEnd = ClassFileScanner.findConstantPoolEnd(classWithPatternOnlyInCode);
        assertTrue(cpEnd > 10 && cpEnd < classWithPatternOnlyInCode.length);

        assertFalse(TransformerRuntimeHelper.containsSubscribeEvent(classWithPatternOnlyInCode));
        assertFalse(TransformerRuntimeHelper.containsSideOnly(classWithPatternOnlyInCode));
        assertEquals(
                0,
                TransformerRuntimeHelper.checkEventBytesFast(getClass().getClassLoader(), classWithPatternOnlyInCode));

        byte[] classWithAnn = buildSimpleClass("com/example/AnnotatedWidget", "java/lang/Object", true);
        assertTrue(TransformerRuntimeHelper.containsSubscribeEvent(classWithAnn));

        DeobfRuntimeHelper.recordSuperHeader(
                "com/example/CachedChild", "java/lang/Object", new String[] {"java/io/Serializable"});
        ClassFileScanner.SuperHeader cached = DeobfRuntimeHelper.getCachedSuperHeader("com/example/CachedChild");
        assertNotNull(cached);
        assertEquals("java/lang/Object", cached.superName);
        assertArrayEquals(new String[] {"java/io/Serializable"}, cached.interfaces);
    }

    private static void verifyBytecode(byte[] bytes, String label) {
        StringWriter sw = new StringWriter();
        CheckClassAdapter.verify(
                new ClassReader(bytes), Batch1OptimizationTest.class.getClassLoader(), false, new PrintWriter(sw));
        String out = sw.toString();
        assertTrue(out.isEmpty() || !out.contains("Error"), "Verification failure in " + label + ":\n" + out);
    }

    private static byte[] buildSyntheticFallbackResourceManager() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V1_8, ACC_PUBLIC, ResourcePackPatcher.TARGET_FALLBACK_RM, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(
                ACC_PUBLIC, "func_110536_a", "(Ljava/lang/Object;)Ljava/lang/Object;", null, new String[] {
                    "java/io/IOException"
                });
        mv.visitCode();
        mv.visitTypeInsn(NEW, "java/io/FileNotFoundException");
        mv.visitInsn(DUP);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Object", "toString", "()Ljava/lang/String;", false);
        mv.visitMethodInsn(INVOKESPECIAL, "java/io/FileNotFoundException", "<init>", "(Ljava/lang/String;)V", false);
        mv.visitInsn(ATHROW);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSyntheticAbstractResourcePack() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(
                V1_8,
                ACC_PUBLIC | ACC_ABSTRACT,
                ResourcePackPatcher.TARGET_ABSTRACT_RP,
                null,
                "java/lang/Object",
                null);
        MethodVisitor mv = cw.visitMethod(
                ACC_PRIVATE | ACC_STATIC, "func_110592_c", "(Ljava/lang/String;)Ljava/lang/String;", null, null);
        mv.visitCode();
        mv.visitLdcInsn("%s/%s/%s");
        mv.visitInsn(ICONST_3);
        mv.visitTypeInsn(ANEWARRAY, "java/lang/Object");
        mv.visitInsn(DUP);
        mv.visitInsn(ICONST_0);
        mv.visitLdcInsn("assets");
        mv.visitInsn(AASTORE);
        mv.visitInsn(DUP);
        mv.visitInsn(ICONST_1);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "trim", "()Ljava/lang/String;", false);
        mv.visitInsn(AASTORE);
        mv.visitInsn(DUP);
        mv.visitInsn(ICONST_2);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "intern", "()Ljava/lang/String;", false);
        mv.visitInsn(AASTORE);
        mv.visitMethodInsn(
                INVOKESTATIC,
                "java/lang/String",
                "format",
                "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;",
                false);
        mv.visitInsn(ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSyntheticFileResourcePack() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V1_8, ACC_PUBLIC, ResourcePackPatcher.TARGET_FILE_RP, null, "java/lang/Object", new String[] {
            "java/io/Closeable"
        });
        cw.visitField(ACC_PRIVATE, "field_110600_d", "Ljava/util/zip/ZipFile;", null, null)
                .visitEnd();

        MethodVisitor has = cw.visitMethod(ACC_PUBLIC, "func_110593_b", "(Ljava/lang/String;)Z", null, null);
        has.visitCode();
        has.visitVarInsn(ALOAD, 0);
        has.visitFieldInsn(GETFIELD, ResourcePackPatcher.TARGET_FILE_RP, "field_110600_d", "Ljava/util/zip/ZipFile;");
        has.visitVarInsn(ALOAD, 1);
        has.visitMethodInsn(
                INVOKEVIRTUAL,
                "java/util/zip/ZipFile",
                "getEntry",
                "(Ljava/lang/String;)Ljava/util/zip/ZipEntry;",
                false);
        Label isNull = new Label();
        has.visitJumpInsn(IFNULL, isNull);
        has.visitInsn(ICONST_1);
        has.visitInsn(IRETURN);
        has.visitLabel(isNull);
        has.visitInsn(ICONST_0);
        has.visitInsn(IRETURN);
        has.visitMaxs(0, 0);
        has.visitEnd();

        MethodVisitor getIn = cw.visitMethod(
                ACC_PROTECTED, "func_110591_a", "(Ljava/lang/String;)Ljava/io/InputStream;", null, new String[] {
                    "java/io/IOException"
                });
        getIn.visitCode();
        getIn.visitVarInsn(ALOAD, 0);
        getIn.visitFieldInsn(GETFIELD, ResourcePackPatcher.TARGET_FILE_RP, "field_110600_d", "Ljava/util/zip/ZipFile;");
        getIn.visitVarInsn(ASTORE, 2);
        getIn.visitVarInsn(ALOAD, 2);
        getIn.visitVarInsn(ALOAD, 1);
        getIn.visitMethodInsn(
                INVOKEVIRTUAL,
                "java/util/zip/ZipFile",
                "getEntry",
                "(Ljava/lang/String;)Ljava/util/zip/ZipEntry;",
                false);
        getIn.visitVarInsn(ASTORE, 3);
        getIn.visitVarInsn(ALOAD, 3);
        Label missing = new Label();
        getIn.visitJumpInsn(IFNULL, missing);
        getIn.visitVarInsn(ALOAD, 2);
        getIn.visitVarInsn(ALOAD, 3);
        getIn.visitMethodInsn(
                INVOKEVIRTUAL,
                "java/util/zip/ZipFile",
                "getInputStream",
                "(Ljava/util/zip/ZipEntry;)Ljava/io/InputStream;",
                false);
        getIn.visitInsn(ARETURN);
        getIn.visitLabel(missing);
        getIn.visitTypeInsn(NEW, "java/io/FileNotFoundException");
        getIn.visitInsn(DUP);
        getIn.visitVarInsn(ALOAD, 1);
        getIn.visitMethodInsn(INVOKESPECIAL, "java/io/FileNotFoundException", "<init>", "(Ljava/lang/String;)V", false);
        getIn.visitInsn(ATHROW);
        getIn.visitMaxs(0, 0);
        getIn.visitEnd();

        MethodVisitor close = cw.visitMethod(ACC_PUBLIC, "close", "()V", null, new String[] {"java/io/IOException"});
        close.visitCode();
        close.visitVarInsn(ALOAD, 0);
        close.visitInsn(ACONST_NULL);
        close.visitFieldInsn(PUTFIELD, ResourcePackPatcher.TARGET_FILE_RP, "field_110600_d", "Ljava/util/zip/ZipFile;");
        close.visitInsn(RETURN);
        close.visitMaxs(0, 0);
        close.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSyntheticFolderResourcePack() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V1_8, ACC_PUBLIC, ResourcePackPatcher.TARGET_FOLDER_RP, null, "java/lang/Object", null);

        MethodVisitor validate = cw.visitMethod(
                ACC_PROTECTED | ACC_STATIC, "func_191384_a", "(Ljava/io/File;Ljava/lang/String;)Z", null, new String[] {
                    "java/io/IOException"
                });
        validate.visitCode();
        validate.visitVarInsn(ALOAD, 0);
        validate.visitMethodInsn(INVOKEVIRTUAL, "java/io/File", "getCanonicalPath", "()Ljava/lang/String;", false);
        validate.visitVarInsn(ALOAD, 1);
        validate.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "endsWith", "(Ljava/lang/String;)Z", false);
        validate.visitInsn(IRETURN);
        validate.visitMaxs(0, 0);
        validate.visitEnd();

        MethodVisitor domains = cw.visitMethod(ACC_PUBLIC, "func_110587_b", "()Ljava/util/Set;", null, null);
        domains.visitCode();
        domains.visitMethodInsn(INVOKESTATIC, "java/util/Collections", "emptySet", "()Ljava/util/Set;", false);
        domains.visitInsn(ARETURN);
        domains.visitMaxs(0, 0);
        domains.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSimpleClass(String name, String superName, boolean annotateSubscribeEvent) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(V1_8, ACC_PUBLIC, name, null, superName, null);
        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "run", "()V", null, null);
        if (annotateSubscribeEvent) {
            mv.visitAnnotation("Lnet/minecraftforge/fml/common/eventhandler/SubscribeEvent;", true)
                    .visitEnd();
        }
        mv.visitCode();
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
