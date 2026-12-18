package com.shiver.cleanroomturbo.runtime.bytecode;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.ClassNode;

class ClassFileScannerTest implements Opcodes {

    @Test
    void innerClassSignaturesKeepAsmRemapping() {
        String[] signatures = {
            "<T:La.Inner;>Ljava/lang/Object;",
            "<T:La.Inner.Deep;>Ljava/lang/Object;",
            "<T:La<Ljava/lang/String;>.Inner;>Ljava/lang/Object;",
            "<T:Louter/Owner<Ljava/lang/String;>.Inner;>Ljava/lang/Object;",
            "<T:La,b.Inner;>Ljava/lang/Object;",
            "<T:La=b.Inner;>Ljava/lang/Object;",
            "<T:La(b.Inner;>Ljava/lang/Object;",
            "<T:Ljava/util/List<La,b.Inner;>;>Ljava/lang/Object;"
        };
        var mappings = Map.of(
                "a", "net/minecraft/Outer",
                "outer/Owner$Inner", "net/minecraft/Owner$Renamed",
                "a,b", "mapped/CommaOuter",
                "a=b", "mapped/EqualsOuter",
                "a(b", "mapped/ParenOuter");
        DeobfRuntimeHelper.onSetup(null, mappings, Map.of(), Map.of(), Map.of(), Map.of());
        for (String signature : signatures) {
            ClassWriter source = new ClassWriter(0);
            source.visit(V21, ACC_PUBLIC, "demo/Generic", signature, "java/lang/Object", null);
            source.visitEnd();
            byte[] original = source.toByteArray();
            // 以 ASM 的实际重映射结果为依据，确保快速扫描不能跳过这些签名。
            ClassWriter output = new ClassWriter(0);
            new ClassReader(original)
                    .accept(
                            new ClassRemapper(output, new Remapper(ASM9) {
                                @Override
                                public String map(String name) {
                                    return mappings.getOrDefault(name, name);
                                }
                            }),
                            0);
            var remapped = new ClassNode();
            new ClassReader(output.toByteArray()).accept(remapped, 0);
            assertNotEquals(signature, remapped.signature);
            assertFalse(
                    ClassFileScanner.canProveUnmapped(
                            original,
                            ClassFileScanner.Utf8ByteSet.fromStrings(mappings.keySet()),
                            ClassFileScanner.Utf8ByteSet.EMPTY),
                    signature);
            assertFalse(DeobfRuntimeHelper.canSkipDeobf("demo.Generic", original, false), signature);
        }

        // Nested mapped signatures + multi-level inner classes stay conservative
        String[] extraUnsafe = {
            "<T:Ljava/util/List<Louter/Owner<Ljava/lang/String;>.Inner;>;>Ljava/lang/Object;",
            "<T:Lcom/example/Outer<La;>.Inner<Ljava/lang/String;>.Deep;>Ljava/lang/Object;"
        };
        ClassFileScanner.Utf8ByteSet changedSet = ClassFileScanner.Utf8ByteSet.fromStrings(mappings.keySet());
        for (String sig : extraUnsafe) {
            ClassWriter cw = new ClassWriter(0);
            cw.visit(V21, ACC_PUBLIC, "demo/ExtraUnsafe", sig, "java/lang/Object", null);
            cw.visitEnd();
            assertFalse(
                    ClassFileScanner.canProveUnmapped(cw.toByteArray(), changedSet, ClassFileScanner.Utf8ByteSet.EMPTY),
                    sig);
        }

        // Unmapped dot generic signatures (fastutil spliterators) + log strings with L/./; still fast-skip cleanly
        String[] safeDotUtf8s = {
            "Lit/unimi/dsi/fastutil/chars/Char2ObjectArrayMap<TV;>.EntrySet.EntrySetSpliterator;",
            "Lit/unimi/dsi/fastutil/ints/Int2ObjectOpenHashMap<TV;>.MapSpliterator<TConsumerType;TSplitType;>;"
        };
        for (String safeSig : safeDotUtf8s) {
            ClassWriter cw = new ClassWriter(0);
            cw.visit(V21, ACC_PUBLIC, "demo/SafeFastutil", safeSig, "java/lang/Object", null);
            cw.visitEnd();
            byte[] b = cw.toByteArray();
            assertTrue(ClassFileScanner.canProveUnmapped(b, changedSet, ClassFileScanner.Utf8ByteSet.EMPTY), safeSig);
            assertTrue(DeobfRuntimeHelper.canSkipDeobf("demo.SafeFastutil", b, false), safeSig);
        }
        ClassWriter logStrCw = new ClassWriter(0);
        logStrCw.visit(V21, ACC_PUBLIC, "demo/LogHolder", null, "java/lang/Object", null);
        logStrCw.visitField(
                        ACC_PUBLIC | ACC_STATIC | ACC_FINAL,
                        "MSG",
                        "Ljava/lang/String;",
                        null,
                        "LOD bias via buffer glTexEnv is not supported; use glTexParameterf(a.b);")
                .visitEnd();
        logStrCw.visitEnd();
        byte[] logBytes = logStrCw.toByteArray();
        assertTrue(ClassFileScanner.canProveUnmapped(logBytes, changedSet, ClassFileScanner.Utf8ByteSet.EMPTY));
        assertTrue(DeobfRuntimeHelper.canSkipDeobf("demo.LogHolder", logBytes, false));
    }

    @Test
    void scansSuperInterfacesMinecraftAndObfuscationAccurately() {
        byte[] plainBytes = generateClass(
                "com/example/PlainHelper",
                "java/lang/Object",
                new String[] {"java/io/Serializable"},
                "java/lang/StringBuilder");
        ClassFileScanner.SuperHeader h1 = ClassFileScanner.readSuperAndInterfaces(plainBytes);
        assertNotNull(h1);
        assertEquals("java/lang/Object", h1.superName);
        assertArrayEquals(new String[] {"java/io/Serializable"}, h1.interfaces);

        ClassFileScanner.DeobfScanResult r1 = ClassFileScanner.scanForDeobf(plainBytes, Set.of("a", "aob", "et"));
        assertTrue(r1.validClassFile);
        assertEquals("com/example/PlainHelper", r1.thisName);
        assertFalse(r1.containsMinecraftPrefix);
        assertFalse(r1.mentionsObfuscatedType);

        byte[] mcRefBytes =
                generateClass("com/example/McHelper", "java/lang/Object", new String[0], "net/minecraft/world/World");
        ClassFileScanner.DeobfScanResult r2 = ClassFileScanner.scanForDeobf(mcRefBytes, Set.of("a", "aob"));
        assertTrue(r2.validClassFile);
        assertTrue(r2.containsMinecraftPrefix);

        byte[] obfBytes = generateClass("com/example/ObfRef", "java/lang/Object", new String[0], "aob$1");
        ClassFileScanner.DeobfScanResult r3 = ClassFileScanner.scanForDeobf(obfBytes, Set.of("a", "aob"));
        assertTrue(r3.validClassFile);
        assertTrue(r3.mentionsObfuscatedType);
    }

    @Test
    void canProveUnmappedHandlesSrgMinecraftRefsGenericsAndHazards() {
        ClassFileScanner.Utf8ByteSet changedClasses =
                ClassFileScanner.Utf8ByteSet.fromStrings(Set.of("a", "aob", "bib$1"));
        ClassFileScanner.Utf8ByteSet changedMembers = ClassFileScanner.Utf8ByteSet.fromStrings(Set.of("a", "ab"));

        // Safe mod class referencing net/minecraft/world/World + SRG method + primitive minecraft field
        ClassWriter safeCw = new ClassWriter(0);
        safeCw.visit(V21, ACC_PUBLIC, "com/example/ModSafe", "Ljava/lang/Object;", "net/minecraft/world/World", null);
        MethodVisitor safeMv = safeCw.visitMethod(
                ACC_PUBLIC,
                "func_72956_a",
                "(Lnet/minecraft/world/World;)V",
                "(Ljava/util/List<Lnet/minecraft/entity/Entity;>;)V",
                null);
        safeMv.visitCode();
        safeMv.visitVarInsn(ALOAD, 1);
        safeMv.visitFieldInsn(GETFIELD, "net/minecraft/entity/Entity", "field_70165_t", "D");
        safeMv.visitInsn(POP2);
        safeMv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraft/world/World", "func_72820_D", "()J", false);
        safeMv.visitInsn(POP2);
        safeMv.visitInsn(RETURN);
        safeMv.visitMaxs(2, 2);
        safeMv.visitEnd();
        safeCw.visitEnd();
        assertTrue(ClassFileScanner.canProveUnmapped(safeCw.toByteArray(), changedClasses, changedMembers));

        // Conservative: StaticFixingMethodVisitor target (net/minecraft/* owner + Lnet/minecraft/* field desc)
        ClassWriter staticMcCw = new ClassWriter(0);
        staticMcCw.visit(V21, ACC_PUBLIC, "com/example/StaticMc", null, "java/lang/Object", null);
        MethodVisitor staticMv =
                staticMcCw.visitMethod(ACC_PUBLIC | ACC_STATIC, "getAir", "()Lnet/minecraft/block/Block;", null, null);
        staticMv.visitCode();
        staticMv.visitFieldInsn(
                GETSTATIC, "net/minecraft/init/Blocks", "field_150350_a", "Lnet/minecraft/block/Block;");
        staticMv.visitInsn(ARETURN);
        staticMv.visitMaxs(1, 0);
        staticMv.visitEnd();
        staticMcCw.visitEnd();
        byte[] staticMcBytes = staticMcCw.toByteArray();
        assertFalse(ClassFileScanner.canProveUnmapped(staticMcBytes, changedClasses, changedMembers));
        // With verified declared descriptor matcher, identical descriptor allows safe skip; mismatch stays conservative
        assertTrue(ClassFileScanner.canProveUnmapped(
                staticMcBytes,
                changedClasses,
                changedMembers,
                (o, f, d) -> "net/minecraft/init/Blocks".equals(o)
                        && "field_150350_a".equals(f)
                        && "Lnet/minecraft/block/Block;".equals(d)));
        assertFalse(
                ClassFileScanner.canProveUnmapped(staticMcBytes, changedClasses, changedMembers, (o, f, d) -> false));

        // Unsafe: generic signature containing obfuscated inner class bib$1$Inner
        ClassWriter genObfCw = new ClassWriter(0);
        genObfCw.visit(
                V21, ACC_PUBLIC, "com/example/GenObf", "Ljava/util/List<Lbib$1$Custom;>;", "java/lang/Object", null);
        genObfCw.visitEnd();
        assertFalse(ClassFileScanner.canProveUnmapped(genObfCw.toByteArray(), changedClasses, changedMembers));

        // Unsafe: declared method overriding short obf name "a"
        ClassWriter methObfCw = new ClassWriter(0);
        methObfCw.visit(V21, ACC_PUBLIC, "com/example/DeclObf", null, "net/minecraft/block/Block", null);
        MethodVisitor mvObf = methObfCw.visitMethod(ACC_PUBLIC, "a", "()V", null, null);
        mvObf.visitCode();
        mvObf.visitInsn(RETURN);
        mvObf.visitMaxs(0, 1);
        mvObf.visitEnd();
        methObfCw.visitEnd();
        assertFalse(ClassFileScanner.canProveUnmapped(methObfCw.toByteArray(), changedClasses, changedMembers));

        // Unsafe: "!*" signature hazard
        ClassWriter bangCw = new ClassWriter(0);
        bangCw.visit(V21, ACC_PUBLIC, "com/example/BangSig", "!*Lcom/example/BangSig;", "java/lang/Object", null);
        bangCw.visitEnd();
        assertFalse(ClassFileScanner.canProveUnmapped(bangCw.toByteArray(), changedClasses, changedMembers));

        // Unsafe: broken Code max_stack == 0 (like ASM transformers omitting visitMaxs(0, 0))
        ClassWriter brokenStackCw = new ClassWriter(0);
        brokenStackCw.visit(V1_8, ACC_PUBLIC, "com/example/BrokenStack", null, "java/lang/Object", null);
        MethodVisitor brokenMv =
                brokenStackCw.visitMethod(ACC_PUBLIC, "setBroken", "(Ljava/lang/Object;)V", null, null);
        brokenMv.visitCode();
        brokenMv.visitVarInsn(ALOAD, 1);
        brokenMv.visitInsn(POP);
        brokenMv.visitInsn(RETURN);
        // Intentionally call visitMaxs(0, 2) to simulate missing visitMaxs with max_stack=0
        brokenMv.visitMaxs(0, 2);
        brokenMv.visitEnd();
        brokenStackCw.visitEnd();
        assertFalse(ClassFileScanner.canProveUnmapped(brokenStackCw.toByteArray(), changedClasses, changedMembers));

        // Re-entrant runTransformers guard: even valid bytes must NOT skip Deobf if upstream transformer modified bytes
        byte[] origBytes = safeCw.toByteArray();
        byte[] clonedModified = origBytes.clone();
        Map<String, String> testFieldDescs = new HashMap<>();
        testFieldDescs.put("UP", "Lnet/minecraft/util/EnumFacing;");
        BiFunction<String, String, String> remapperMock =
                (owner, field) -> "net/minecraft/util/EnumFacing".equals(owner) ? testFieldDescs.get(field) : null;
        // Wrap mock also implementing Consumer<String> via proxy or helper? DeobfRuntimeHelper checks Consumer &
        // BiFunction
        class MockRemapper implements Consumer<String>, BiFunction<String, String, String> {
            @Override
            public void accept(String s) {}

            @Override
            public String apply(String o, String f) {
                return remapperMock.apply(o, f);
            }
        }
        MockRemapper mock = new MockRemapper();
        DeobfRuntimeHelper.onSetup(
                mock,
                Map.of("a", "net/minecraft/Dummy", "fa", "net/minecraft/util/EnumFacing"),
                Map.of("net/minecraft/block/Block", Map.of("a()V", "func_1")),
                Map.of(),
                Map.of("net/minecraft/block/Block", Map.of("a()V", "func_1")),
                Map.of());
        byte[] prev = DeobfRuntimeHelper.enterTransform(origBytes);
        try {
            assertTrue(DeobfRuntimeHelper.canSkipDeobf("com.example.ModSafe", origBytes, false));
            assertFalse(DeobfRuntimeHelper.canSkipDeobf("com.example.ModSafe", clonedModified, false));

            // Null getFieldType (SRG net/minecraft/* field like Blocks.field_150350_a) -> safe to skip
            byte[] prevStatic = DeobfRuntimeHelper.enterTransform(staticMcBytes);
            try {
                assertTrue(DeobfRuntimeHelper.canSkipDeobf("com.example.StaticMc", staticMcBytes, false));
            } finally {
                DeobfRuntimeHelper.exitTransform(prevStatic);
            }

            // Matching mapped getFieldType (EnumFacing.UP -> Lnet/minecraft/util/EnumFacing;) -> safe to skip
            ClassWriter enumOkCw = new ClassWriter(0);
            enumOkCw.visit(V21, ACC_PUBLIC, "com/example/EnumOk", null, "java/lang/Object", null);
            MethodVisitor eok = enumOkCw.visitMethod(
                    ACC_PUBLIC | ACC_STATIC, "up", "()Lnet/minecraft/util/EnumFacing;", null, null);
            eok.visitCode();
            eok.visitFieldInsn(GETSTATIC, "net/minecraft/util/EnumFacing", "UP", "Lnet/minecraft/util/EnumFacing;");
            eok.visitInsn(ARETURN);
            eok.visitMaxs(1, 0);
            eok.visitEnd();
            enumOkCw.visitEnd();
            byte[] enumOkBytes = enumOkCw.toByteArray();
            byte[] prevEok = DeobfRuntimeHelper.enterTransform(enumOkBytes);
            try {
                assertTrue(DeobfRuntimeHelper.canSkipDeobf("com.example.EnumOk", enumOkBytes, false));
            } finally {
                DeobfRuntimeHelper.exitTransform(prevEok);
            }

            // Mismatched mapped getFieldType -> MUST NOT skip so StaticFixingMethodVisitor fixes desc
            ClassWriter enumBadCw = new ClassWriter(0);
            enumBadCw.visit(V21, ACC_PUBLIC, "com/example/EnumBad", null, "java/lang/Object", null);
            MethodVisitor ebad =
                    enumBadCw.visitMethod(ACC_PUBLIC | ACC_STATIC, "up", "()Lnet/minecraft/block/Block;", null, null);
            ebad.visitCode();
            ebad.visitFieldInsn(GETSTATIC, "net/minecraft/util/EnumFacing", "UP", "Lnet/minecraft/block/Block;");
            ebad.visitInsn(ARETURN);
            ebad.visitMaxs(1, 0);
            ebad.visitEnd();
            enumBadCw.visitEnd();
            byte[] enumBadBytes = enumBadCw.toByteArray();
            byte[] prevEbad = DeobfRuntimeHelper.enterTransform(enumBadBytes);
            try {
                assertFalse(DeobfRuntimeHelper.canSkipDeobf("com.example.EnumBad", enumBadBytes, false));
            } finally {
                DeobfRuntimeHelper.exitTransform(prevEbad);
            }

            // Owner-scoped changedMembers: unmapped POJO declaring & accessing field "a" -> safe to skip!
            ClassWriter pojoCw = new ClassWriter(0);
            pojoCw.visit(V21, ACC_PUBLIC, "com/example/PojoVec", null, "java/lang/Object", null);
            pojoCw.visitField(ACC_PUBLIC, "a", "D", null, null).visitEnd();
            MethodVisitor pmv = pojoCw.visitMethod(ACC_PUBLIC, "getA", "()D", null, null);
            pmv.visitCode();
            pmv.visitVarInsn(ALOAD, 0);
            pmv.visitFieldInsn(GETFIELD, "com/example/PojoVec", "a", "D");
            pmv.visitInsn(DRETURN);
            pmv.visitMaxs(2, 1);
            pmv.visitEnd();
            pojoCw.visitEnd();
            byte[] pojoBytes = pojoCw.toByteArray();
            byte[] prevPojo = DeobfRuntimeHelper.enterTransform(pojoBytes);
            try {
                assertTrue(DeobfRuntimeHelper.canSkipDeobf("com.example.PojoVec", pojoBytes, false));
            } finally {
                DeobfRuntimeHelper.exitTransform(prevPojo);
            }

            // Unsafe owner-scoped changedMember: subclass of mapped Block declaring "a" -> must NOT skip!
            byte[] declObfBytes = methObfCw.toByteArray();
            byte[] prevDecl = DeobfRuntimeHelper.enterTransform(declObfBytes);
            try {
                assertFalse(DeobfRuntimeHelper.canSkipDeobf("com.example.DeclObf", declObfBytes, false));
            } finally {
                DeobfRuntimeHelper.exitTransform(prevDecl);
            }

            // Broken stack (max_stack == 0) must NEVER skip Deobf via DeobfRuntimeHelper either
            byte[] brokenBytes = brokenStackCw.toByteArray();
            byte[] prevBroken = DeobfRuntimeHelper.enterTransform(brokenBytes);
            try {
                assertFalse(DeobfRuntimeHelper.canSkipDeobf("com.example.BrokenStack", brokenBytes, false));
            } finally {
                DeobfRuntimeHelper.exitTransform(prevBroken);
            }

            // Referencing colliding method "a" on mapped owner Block -> must NOT skip
            ClassWriter callMappedCw = new ClassWriter(0);
            callMappedCw.visit(V21, ACC_PUBLIC, "com/example/CallMapped", null, "java/lang/Object", null);
            MethodVisitor cmv = callMappedCw.visitMethod(
                    ACC_PUBLIC | ACC_STATIC, "call", "(Lnet/minecraft/block/Block;)V", null, null);
            cmv.visitCode();
            cmv.visitVarInsn(ALOAD, 0);
            cmv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraft/block/Block", "a", "()V", false);
            cmv.visitInsn(RETURN);
            cmv.visitMaxs(1, 1);
            cmv.visitEnd();
            callMappedCw.visitEnd();
            byte[] callMappedBytes = callMappedCw.toByteArray();
            byte[] prevCallMapped = DeobfRuntimeHelper.enterTransform(callMappedBytes);
            try {
                assertFalse(DeobfRuntimeHelper.canSkipDeobf("com.example.CallMapped", callMappedBytes, false));
            } finally {
                DeobfRuntimeHelper.exitTransform(prevCallMapped);
            }

            // Anonymous class with EnclosingMethod on mapped owner colliding name "a" -> must NOT skip
            ClassWriter enclCw = new ClassWriter(0);
            enclCw.visit(V21, ACC_PUBLIC, "com/example/EnclObf$1", null, "java/lang/Object", null);
            enclCw.visitOuterClass("net/minecraft/block/Block", "a", "()V");
            enclCw.visitEnd();
            byte[] enclBytes = enclCw.toByteArray();
            byte[] prevEncl = DeobfRuntimeHelper.enterTransform(enclBytes);
            try {
                assertFalse(DeobfRuntimeHelper.canSkipDeobf("com.example.EnclObf$1", enclBytes, false));
            } finally {
                DeobfRuntimeHelper.exitTransform(prevEncl);
            }

            // Unsafe InvokeDynamic SAM with colliding name "a" -> must NOT skip!
            ClassWriter indyCw = new ClassWriter(0);
            indyCw.visit(V21, ACC_PUBLIC, "com/example/IndyObf", null, "java/lang/Object", null);
            MethodVisitor imv =
                    indyCw.visitMethod(ACC_PUBLIC | ACC_STATIC, "runLambda", "()Ljava/lang/Runnable;", null, null);
            imv.visitCode();
            Handle bsm = new Handle(
                    H_INVOKESTATIC,
                    "java/lang/invoke/LambdaMetafactory",
                    "metafactory",
                    "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
                    false);
            imv.visitInvokeDynamicInsn("a", "()Ljava/lang/Runnable;", bsm);
            imv.visitInsn(ARETURN);
            imv.visitMaxs(1, 0);
            imv.visitEnd();
            indyCw.visitEnd();
            byte[] indyBytes = indyCw.toByteArray();
            byte[] prevIndy = DeobfRuntimeHelper.enterTransform(indyBytes);
            try {
                assertFalse(DeobfRuntimeHelper.canSkipDeobf("com.example.IndyObf", indyBytes, false));
            } finally {
                DeobfRuntimeHelper.exitTransform(prevIndy);
            }
        } finally {
            DeobfRuntimeHelper.exitTransform(prev);
        }
    }

    private static byte[] generateClass(String name, String superName, String[] ifaces, String refOwner) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(V21, ACC_PUBLIC, name, null, superName, ifaces);
        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "test", "(L" + refOwner + ";)V", null, null);
        mv.visitCode();
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
