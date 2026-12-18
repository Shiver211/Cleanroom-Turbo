package com.shiver.cleanroomturbo.patch.transform;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Patches {@code DeobfuscationTransformer} and {@code FMLDeobfuscatingRemapper} to:
 * <ul>
 *   <li>Skip ASM {@code ClassReader(EXPAND_FRAMES)} + {@code ClassWriter(COMPUTE_MAXS)} when
 *       constant-pool + hierarchy analysis proves no symbol or superclass needs remapping</li>
 *   <li>Skip {@code java/}, {@code javax/}, {@code jdk/}, {@code sun/}, etc. in {@code findAndMergeSuperMaps}</li>
 *   <li>Parse superclass/interfaces from class headers without {@code ClassReader} visitor graph</li>
 *   <li>Share {@code Collections.emptyMap()} instead of allocating {@code HashMap} + {@code ImmutableMap}</li>
 *   <li>Use thread-safe concurrent caches in {@code FMLDeobfuscatingRemapper}</li>
 * </ul>
 */
public final class DeobfuscationPatcher implements Opcodes {

    public static final String TARGET_TRANSFORMER =
            "net/minecraftforge/fml/common/asm/transformers/DeobfuscationTransformer";
    public static final String TARGET_REMAPPER =
            "net/minecraftforge/fml/common/asm/transformers/deobf/FMLDeobfuscatingRemapper";
    private static final String HELPER = "com/shiver/cleanroomturbo/runtime/bytecode/DeobfRuntimeHelper";
    private static final String HEADER = "com/shiver/cleanroomturbo/runtime/bytecode/ClassFileScanner$SuperHeader";

    private DeobfuscationPatcher() {}

    /** Scope the raw input without replacing the caller's dispatcher, returns or exception policy. */
    public static boolean scopeRawTransform(MethodNode method) {
        if ((method.access & (ACC_STATIC | ACC_ABSTRACT | ACC_NATIVE)) != 0) {
            return false;
        }
        int previous = method.maxLocals++;
        LabelNode start = new LabelNode();
        LabelNode success = new LabelNode();
        LabelNode failure = new LabelNode();
        for (AbstractInsnNode insn : method.instructions.toArray()) {
            if (insn.getOpcode() == ARETURN) {
                // All normal exits carry the byte[] on the operand stack.
                method.instructions.set(insn, new JumpInsnNode(GOTO, success));
            }
        }
        InsnList enter = new InsnList();
        enter.add(new VarInsnNode(ALOAD, 3));
        enter.add(new MethodInsnNode(INVOKESTATIC, HELPER, "enterTransform", "([B)[B", false));
        enter.add(new VarInsnNode(ASTORE, previous));
        enter.add(start);
        method.instructions.insert(enter);
        for (LabelNode exit : new LabelNode[] {success, failure}) {
            method.instructions.add(exit);
            method.instructions.add(new VarInsnNode(ALOAD, previous));
            method.instructions.add(new MethodInsnNode(INVOKESTATIC, HELPER, "exitTransform", "([B)V", false));
            method.instructions.add(new InsnNode(exit == success ? ARETURN : ATHROW));
        }
        // Append last: original handlers must retain precedence over this finally block.
        method.tryCatchBlocks.add(new TryCatchBlockNode(start, success, failure, null));
        return true;
    }

    // Even identical input can remap differently after Forge merges another class hierarchy.
    public static final class TransformerPatcher implements ClassPatcher {
        @Override
        public String targetInternalName() {
            return TARGET_TRANSFORMER;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isDeobfEnabled();
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            ClassNode cn = ClassPatcher.readTree(basicClass);
            boolean hasField = false;
            for (FieldNode fn : cn.fields) {
                if ("deobfuscatedEnvironment".equals(fn.name) && "Z".equals(fn.desc)) {
                    hasField = true;
                    break;
                }
            }
            if (!hasField) {
                TurboConfig.warn("DeobfuscationTransformer field mismatch; skipping patch");
                return null;
            }
            boolean patched = false;
            for (MethodNode mn : cn.methods) {
                if ("transform".equals(mn.name) && "(Ljava/lang/String;Ljava/lang/String;[B)[B".equals(mn.desc)) {
                    patched = patchTransformer(mn);
                    break;
                }
            }
            if (!patched) {
                TurboConfig.warn("DeobfuscationTransformer.transform mismatch; skipping patch");
                return null;
            }
            TurboConfig.debugLog("Patched " + TARGET_TRANSFORMER);
            return ClassPatcher.writeFrames(loader, cn);
        }

        private static boolean patchTransformer(MethodNode mn) {
            // Avoid compile-time constant folding so Shadow relocation of org.objectweb.asm does not rewrite the match
            // target.
            String asmClassReader = String.join("/", "org", "objectweb", "asm", "ClassReader");
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof TypeInsnNode tin && tin.getOpcode() == NEW && asmClassReader.equals(tin.desc)) {
                    InsnList skipCheck = new InsnList();
                    LabelNode needDeobf = new LabelNode();
                    skipCheck.add(new VarInsnNode(ALOAD, 1)); // name
                    skipCheck.add(new VarInsnNode(ALOAD, 3)); // basicClass
                    skipCheck.add(new VarInsnNode(ALOAD, 0));
                    skipCheck.add(new FieldInsnNode(GETFIELD, TARGET_TRANSFORMER, "deobfuscatedEnvironment", "Z"));
                    skipCheck.add(new MethodInsnNode(
                            INVOKESTATIC, HELPER, "canSkipDeobf", "(Ljava/lang/String;[BZ)Z", false));
                    skipCheck.add(new JumpInsnNode(IFEQ, needDeobf));
                    skipCheck.add(new VarInsnNode(ALOAD, 3));
                    skipCheck.add(new InsnNode(ARETURN));
                    skipCheck.add(needDeobf);
                    mn.instructions.insertBefore(tin, skipCheck);
                    return true;
                }
            }
            return false;
        }
    }

    public static final class RemapperPatcher implements ClassPatcher {
        @Override
        public String targetInternalName() {
            return TARGET_REMAPPER;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isDeobfEnabled();
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            ClassNode cn = ClassPatcher.readTree(basicClass);

            boolean patchedInit = false;
            boolean patchedSetup = false;
            boolean patchedFind = false;
            boolean patchedMerge = false;
            boolean hasGetFieldType = false;
            boolean hasFieldDescriptions = false;
            for (FieldNode fn : cn.fields) {
                if ("fieldDescriptions".equals(fn.name) && "Ljava/util/Map;".equals(fn.desc)) {
                    hasFieldDescriptions = true;
                    break;
                }
            }

            for (MethodNode mn : cn.methods) {
                if ("<init>".equals(mn.name) && "()V".equals(mn.desc)) {
                    patchedInit = patchInit(mn, hasFieldDescriptions);
                } else if ("setup".equals(mn.name) || "setupLoadOnly".equals(mn.name)) {
                    patchedSetup |= patchSetup(mn);
                } else if ("findAndMergeSuperMaps".equals(mn.name) && "(Ljava/lang/String;)V".equals(mn.desc)) {
                    mn.access = (mn.access & ~(ACC_PRIVATE | ACC_PROTECTED)) | ACC_PUBLIC;
                    patchedFind = rewriteFindAndMergeSuperMaps(mn);
                } else if ("mergeSuperMaps".equals(mn.name)
                        && "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;)V".equals(mn.desc)) {
                    patchedMerge = rewriteMergeSuperMaps(mn);
                } else if ("getFieldType".equals(mn.name)
                        && "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;".equals(mn.desc)) {
                    mn.access = (mn.access & ~(ACC_PRIVATE | ACC_PROTECTED)) | ACC_PUBLIC;
                    hasGetFieldType = true;
                } else if ("getFieldMap".equals(mn.name) || "getMethodMap".equals(mn.name)) {
                    guardNullTypeLookup(mn);
                }
            }

            if (!patchedInit || !patchedSetup || !patchedFind || !patchedMerge) {
                TurboConfig.warn("FMLDeobfuscatingRemapper mismatch (init=" + patchedInit
                        + ", setup=" + patchedSetup + ", find=" + patchedFind
                        + ", merge=" + patchedMerge + "); skipping patch");
                return null;
            }
            addCallbackBridges(cn, hasGetFieldType);
            TurboConfig.debugLog("Patched " + TARGET_REMAPPER);
            return ClassPatcher.writeFrames(loader, cn);
        }

        private static void addCallbackBridges(ClassNode cn, boolean hasGetFieldType) {
            if (!cn.interfaces.contains("java/util/function/Consumer")) {
                cn.interfaces.add("java/util/function/Consumer");
            }
            boolean hasAccept = false;
            boolean hasBiApply = false;
            for (MethodNode mn : cn.methods) {
                if ("accept".equals(mn.name) && "(Ljava/lang/Object;)V".equals(mn.desc)) {
                    hasAccept = true;
                } else if ("apply".equals(mn.name)
                        && "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;".equals(mn.desc)) {
                    hasBiApply = true;
                }
            }
            if (!hasAccept) {
                MethodNode accept =
                        new MethodNode(ACC_PUBLIC | ACC_SYNTHETIC, "accept", "(Ljava/lang/Object;)V", null, null);
                accept.visitCode();
                accept.visitVarInsn(ALOAD, 0);
                accept.visitVarInsn(ALOAD, 1);
                accept.visitTypeInsn(CHECKCAST, "java/lang/String");
                accept.visitMethodInsn(
                        INVOKEVIRTUAL, TARGET_REMAPPER, "findAndMergeSuperMaps", "(Ljava/lang/String;)V", false);
                accept.visitInsn(RETURN);
                accept.visitMaxs(2, 2);
                accept.visitEnd();
                cn.methods.add(accept);
            }
            if (hasGetFieldType) {
                if (!cn.interfaces.contains("java/util/function/BiFunction")) {
                    cn.interfaces.add("java/util/function/BiFunction");
                }
                if (!hasBiApply) {
                    MethodNode apply = new MethodNode(
                            ACC_PUBLIC | ACC_SYNTHETIC,
                            "apply",
                            "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                            null,
                            null);
                    apply.visitCode();
                    apply.visitVarInsn(ALOAD, 0);
                    apply.visitVarInsn(ALOAD, 1);
                    apply.visitTypeInsn(CHECKCAST, "java/lang/String");
                    apply.visitVarInsn(ALOAD, 2);
                    apply.visitTypeInsn(CHECKCAST, "java/lang/String");
                    apply.visitMethodInsn(
                            INVOKEVIRTUAL,
                            TARGET_REMAPPER,
                            "getFieldType",
                            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                            false);
                    Label isNull = new Label();
                    apply.visitInsn(DUP);
                    apply.visitJumpInsn(IFNULL, isNull);
                    apply.visitVarInsn(ALOAD, 0);
                    apply.visitInsn(SWAP);
                    apply.visitMethodInsn(
                            INVOKEVIRTUAL, TARGET_REMAPPER, "mapDesc", "(Ljava/lang/String;)Ljava/lang/String;", false);
                    apply.visitLabel(isNull);
                    apply.visitInsn(ARETURN);
                    apply.visitMaxs(3, 3);
                    apply.visitEnd();
                    cn.methods.add(apply);
                }
            }
        }

        private static boolean patchInit(MethodNode mn, boolean hasFieldDescriptions) {
            AbstractInsnNode ret = null;
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == RETURN) {
                    ret = insn;
                }
            }
            if (ret == null) {
                return false;
            }
            InsnList add = new InsnList();
            // ConcurrentHashMap.newKeySet() for negativeCacheMethods and negativeCacheFields
            add.add(new VarInsnNode(ALOAD, 0));
            add.add(new MethodInsnNode(
                    INVOKESTATIC,
                    "java/util/concurrent/ConcurrentHashMap",
                    "newKeySet",
                    "()Ljava/util/concurrent/ConcurrentHashMap$KeySetView;",
                    false));
            add.add(new FieldInsnNode(PUTFIELD, TARGET_REMAPPER, "negativeCacheMethods", "Ljava/util/Set;"));
            add.add(new VarInsnNode(ALOAD, 0));
            add.add(new MethodInsnNode(
                    INVOKESTATIC,
                    "java/util/concurrent/ConcurrentHashMap",
                    "newKeySet",
                    "()Ljava/util/concurrent/ConcurrentHashMap$KeySetView;",
                    false));
            add.add(new FieldInsnNode(PUTFIELD, TARGET_REMAPPER, "negativeCacheFields", "Ljava/util/Set;"));
            if (hasFieldDescriptions) {
                add.add(new VarInsnNode(ALOAD, 0));
                add.add(new TypeInsnNode(NEW, "java/util/concurrent/ConcurrentHashMap"));
                add.add(new InsnNode(DUP));
                add.add(new IntInsnNode(SIPUSH, 512));
                add.add(new MethodInsnNode(
                        INVOKESPECIAL, "java/util/concurrent/ConcurrentHashMap", "<init>", "(I)V", false));
                add.add(new FieldInsnNode(PUTFIELD, TARGET_REMAPPER, "fieldDescriptions", "Ljava/util/Map;"));
            }
            mn.instructions.insertBefore(ret, add);
            return true;
        }

        private static boolean patchSetup(MethodNode mn) {
            AbstractInsnNode ret = null;
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == RETURN) {
                    ret = insn;
                }
            }
            if (ret == null) {
                return false;
            }

            InsnList add = new InsnList();
            // Replace methodNameMaps / fieldNameMaps with pre-sized ConcurrentHashMap
            add.add(new VarInsnNode(ALOAD, 0));
            add.add(new TypeInsnNode(NEW, "java/util/concurrent/ConcurrentHashMap"));
            add.add(new InsnNode(DUP));
            add.add(new VarInsnNode(ALOAD, 0));
            add.add(new FieldInsnNode(GETFIELD, TARGET_REMAPPER, "rawMethodMaps", "Ljava/util/Map;"));
            add.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/Map", "size", "()I", true));
            add.add(new InsnNode(ICONST_2));
            add.add(new InsnNode(IMUL));
            add.add(new IntInsnNode(SIPUSH, 256));
            add.add(new MethodInsnNode(INVOKESTATIC, "java/lang/Math", "max", "(II)I", false));
            add.add(new MethodInsnNode(
                    INVOKESPECIAL, "java/util/concurrent/ConcurrentHashMap", "<init>", "(I)V", false));
            add.add(new FieldInsnNode(PUTFIELD, TARGET_REMAPPER, "methodNameMaps", "Ljava/util/Map;"));

            add.add(new VarInsnNode(ALOAD, 0));
            add.add(new TypeInsnNode(NEW, "java/util/concurrent/ConcurrentHashMap"));
            add.add(new InsnNode(DUP));
            add.add(new VarInsnNode(ALOAD, 0));
            add.add(new FieldInsnNode(GETFIELD, TARGET_REMAPPER, "rawFieldMaps", "Ljava/util/Map;"));
            add.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/Map", "size", "()I", true));
            add.add(new InsnNode(ICONST_2));
            add.add(new InsnNode(IMUL));
            add.add(new IntInsnNode(SIPUSH, 256));
            add.add(new MethodInsnNode(INVOKESTATIC, "java/lang/Math", "max", "(II)I", false));
            add.add(new MethodInsnNode(
                    INVOKESPECIAL, "java/util/concurrent/ConcurrentHashMap", "<init>", "(I)V", false));
            add.add(new FieldInsnNode(PUTFIELD, TARGET_REMAPPER, "fieldNameMaps", "Ljava/util/Map;"));

            // Register maps with DeobfRuntimeHelper.onSetup(...)
            add.add(new VarInsnNode(ALOAD, 0));
            add.add(new VarInsnNode(ALOAD, 0));
            add.add(new FieldInsnNode(
                    GETFIELD, TARGET_REMAPPER, "classNameBiMap", "Lcom/google/common/collect/BiMap;"));
            add.add(new VarInsnNode(ALOAD, 0));
            add.add(new FieldInsnNode(GETFIELD, TARGET_REMAPPER, "rawMethodMaps", "Ljava/util/Map;"));
            add.add(new VarInsnNode(ALOAD, 0));
            add.add(new FieldInsnNode(GETFIELD, TARGET_REMAPPER, "rawFieldMaps", "Ljava/util/Map;"));
            add.add(new VarInsnNode(ALOAD, 0));
            add.add(new FieldInsnNode(GETFIELD, TARGET_REMAPPER, "methodNameMaps", "Ljava/util/Map;"));
            add.add(new VarInsnNode(ALOAD, 0));
            add.add(new FieldInsnNode(GETFIELD, TARGET_REMAPPER, "fieldNameMaps", "Ljava/util/Map;"));
            add.add(new MethodInsnNode(
                    INVOKESTATIC,
                    HELPER,
                    "onSetup",
                    "(Ljava/lang/Object;Ljava/util/Map;Ljava/util/Map;Ljava/util/Map;Ljava/util/Map;Ljava/util/Map;)V",
                    false));

            mn.instructions.insertBefore(ret, add);
            return true;
        }

        private static void guardNullTypeLookup(MethodNode mn) {
            InsnList check = new InsnList();
            LabelNode nonNull = new LabelNode();
            check.add(new VarInsnNode(ALOAD, 1));
            check.add(new JumpInsnNode(IFNONNULL, nonNull));
            check.add(new InsnNode(ACONST_NULL));
            check.add(new InsnNode(ARETURN));
            check.add(nonNull);
            mn.instructions.insert(check);
        }

        private static boolean rewriteFindAndMergeSuperMaps(MethodNode mn) {
            mn.instructions.clear();
            mn.tryCatchBlocks.clear();
            mn.localVariables = null;

            MethodVisitor mv = mn;
            mv.visitCode();

            Label tryStart = new Label();
            Label tryEnd = new Label();
            Label catchIO = new Label();
            mv.visitTryCatchBlock(tryStart, tryEnd, catchIO, "java/io/IOException");

            // Skip boot/JDK classes immediately without ClassPatchManager/getClassBytes
            mv.visitVarInsn(ALOAD, 1);
            mv.visitMethodInsn(INVOKESTATIC, HELPER, "isBootOrJdkInternalName", "(Ljava/lang/String;)Z", false);
            Label nonJdk = new Label();
            mv.visitJumpInsn(IFEQ, nonJdk);
            mv.visitVarInsn(ALOAD, 1);
            Label retLabel = new Label();
            mv.visitJumpInsn(IFNULL, retLabel);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET_REMAPPER, "methodNameMaps", "Ljava/util/Map;");
            mv.visitVarInsn(ALOAD, 1);
            mv.visitMethodInsn(INVOKESTATIC, "java/util/Collections", "emptyMap", "()Ljava/util/Map;", false);
            mv.visitMethodInsn(
                    INVOKEINTERFACE,
                    "java/util/Map",
                    "put",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    true);
            mv.visitInsn(POP);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET_REMAPPER, "fieldNameMaps", "Ljava/util/Map;");
            mv.visitVarInsn(ALOAD, 1);
            mv.visitMethodInsn(INVOKESTATIC, "java/util/Collections", "emptyMap", "()Ljava/util/Map;", false);
            mv.visitMethodInsn(
                    INVOKEINTERFACE,
                    "java/util/Map",
                    "put",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    true);
            mv.visitInsn(POP);
            mv.visitLabel(retLabel);
            mv.visitInsn(RETURN);

            mv.visitLabel(nonJdk);
            mv.visitInsn(ACONST_NULL);
            mv.visitVarInsn(ASTORE, 2); // superName
            mv.visitInsn(ICONST_0);
            mv.visitTypeInsn(ANEWARRAY, "java/lang/String");
            mv.visitVarInsn(ASTORE, 3); // interfaces

            Label callMerge = new Label();
            // Fast path: reuse SuperHeader already cached during findClass / canSkipDeobf / mergeSuperMaps
            mv.visitVarInsn(ALOAD, 1);
            mv.visitMethodInsn(
                    INVOKESTATIC, HELPER, "getCachedSuperHeader", "(Ljava/lang/String;)L" + HEADER + ";", false);
            mv.visitVarInsn(ASTORE, 5);
            mv.visitVarInsn(ALOAD, 5);
            Label cacheMiss = new Label();
            mv.visitJumpInsn(IFNULL, cacheMiss);
            mv.visitVarInsn(ALOAD, 5);
            mv.visitFieldInsn(GETFIELD, HEADER, "superName", "Ljava/lang/String;");
            mv.visitVarInsn(ASTORE, 2);
            mv.visitVarInsn(ALOAD, 5);
            mv.visitFieldInsn(GETFIELD, HEADER, "interfaces", "[Ljava/lang/String;");
            mv.visitVarInsn(ASTORE, 3);
            mv.visitJumpInsn(GOTO, callMerge);

            mv.visitLabel(cacheMiss);
            mv.visitLabel(tryStart);
            mv.visitFieldInsn(
                    GETSTATIC,
                    "net/minecraftforge/fml/common/patcher/ClassPatchManager",
                    "INSTANCE",
                    "Lnet/minecraftforge/fml/common/patcher/ClassPatchManager;");
            mv.visitVarInsn(ALOAD, 1);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitMethodInsn(INVOKEVIRTUAL, TARGET_REMAPPER, "map", "(Ljava/lang/String;)Ljava/lang/String;", false);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(
                    GETFIELD, TARGET_REMAPPER, "classLoader", "Lnet/minecraft/launchwrapper/LaunchClassLoader;");
            mv.visitMethodInsn(
                    INVOKEVIRTUAL,
                    "net/minecraftforge/fml/common/patcher/ClassPatchManager",
                    "getPatchedResource",
                    "(Ljava/lang/String;Ljava/lang/String;Lnet/minecraft/launchwrapper/LaunchClassLoader;)[B",
                    false);
            mv.visitVarInsn(ASTORE, 4);

            mv.visitVarInsn(ALOAD, 4);
            mv.visitJumpInsn(IFNULL, callMerge);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitVarInsn(ALOAD, 4);
            mv.visitMethodInsn(
                    INVOKESTATIC, HELPER, "readAndCacheSuperHeader", "(Ljava/lang/String;[B)L" + HEADER + ";", false);
            mv.visitVarInsn(ASTORE, 5);
            mv.visitVarInsn(ALOAD, 5);
            mv.visitJumpInsn(IFNULL, callMerge);
            mv.visitVarInsn(ALOAD, 5);
            mv.visitFieldInsn(GETFIELD, HEADER, "superName", "Ljava/lang/String;");
            mv.visitVarInsn(ASTORE, 2);
            mv.visitVarInsn(ALOAD, 5);
            mv.visitFieldInsn(GETFIELD, HEADER, "interfaces", "[Ljava/lang/String;");
            mv.visitVarInsn(ASTORE, 3);
            mv.visitLabel(tryEnd);

            mv.visitLabel(callMerge);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitVarInsn(ALOAD, 2);
            mv.visitVarInsn(ALOAD, 3);
            mv.visitMethodInsn(
                    INVOKEVIRTUAL,
                    TARGET_REMAPPER,
                    "mergeSuperMaps",
                    "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;)V",
                    false);
            mv.visitInsn(RETURN);

            mv.visitLabel(catchIO);
            mv.visitVarInsn(ASTORE, 4);
            mv.visitFieldInsn(
                    GETSTATIC, "net/minecraftforge/fml/common/FMLLog", "log", "Lorg/apache/logging/log4j/Logger;");
            mv.visitLdcInsn("Error getting patched resource:");
            mv.visitVarInsn(ALOAD, 4);
            mv.visitMethodInsn(
                    INVOKEINTERFACE,
                    "org/apache/logging/log4j/Logger",
                    "error",
                    "(Ljava/lang/String;Ljava/lang/Throwable;)V",
                    true);
            mv.visitInsn(RETURN);

            mv.visitMaxs(5, 6);
            mv.visitEnd();
            return true;
        }

        private static boolean rewriteMergeSuperMaps(MethodNode mn) {
            mn.instructions.clear();
            mn.tryCatchBlocks.clear();
            mn.localVariables = null;

            MethodVisitor mv = mn;
            mv.visitCode();

            // if (classNameBiMap == null || classNameBiMap.isEmpty() || Strings.isNullOrEmpty(superName)) return;
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET_REMAPPER, "classNameBiMap", "Lcom/google/common/collect/BiMap;");
            Label retEarly = new Label();
            mv.visitJumpInsn(IFNULL, retEarly);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET_REMAPPER, "classNameBiMap", "Lcom/google/common/collect/BiMap;");
            mv.visitMethodInsn(INVOKEINTERFACE, "com/google/common/collect/BiMap", "isEmpty", "()Z", true);
            mv.visitJumpInsn(IFNE, retEarly);
            mv.visitVarInsn(ALOAD, 2);
            mv.visitMethodInsn(
                    INVOKESTATIC, "com/google/common/base/Strings", "isNullOrEmpty", "(Ljava/lang/String;)Z", false);
            mv.visitJumpInsn(IFEQ, new Label()); // Wait: we need a clean label here! Let's write cleanly below.

            // Re-clear instructions & emit with explicit Label objects
            mn.instructions.clear();
            Label checkIfaceNull = new Label();
            Label retEarly2 = new Label();

            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET_REMAPPER, "classNameBiMap", "Lcom/google/common/collect/BiMap;");
            mv.visitJumpInsn(IFNULL, retEarly2);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET_REMAPPER, "classNameBiMap", "Lcom/google/common/collect/BiMap;");
            mv.visitMethodInsn(INVOKEINTERFACE, "com/google/common/collect/BiMap", "isEmpty", "()Z", true);
            mv.visitJumpInsn(IFNE, retEarly2);
            mv.visitVarInsn(ALOAD, 2);
            mv.visitMethodInsn(
                    INVOKESTATIC, "com/google/common/base/Strings", "isNullOrEmpty", "(Ljava/lang/String;)Z", false);
            mv.visitJumpInsn(IFEQ, checkIfaceNull);
            mv.visitLabel(retEarly2);
            mv.visitInsn(RETURN);

            // Prepare lazy Map methodMap = null (var 4), Map fieldMap = null (var 5)
            mv.visitLabel(checkIfaceNull);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitVarInsn(ALOAD, 2);
            mv.visitVarInsn(ALOAD, 3);
            mv.visitMethodInsn(
                    INVOKESTATIC,
                    HELPER,
                    "recordSuperHeader",
                    "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;)V",
                    false);
            mv.visitInsn(ACONST_NULL);
            mv.visitVarInsn(ASTORE, 4);
            mv.visitInsn(ACONST_NULL);
            mv.visitVarInsn(ASTORE, 5);

            // Merge helper for superName (index -1) followed by interfaces[0..n-1]
            // int idx = -1 (var 6); int len = interfaces == null ? 0 : interfaces.length (var 7)
            mv.visitInsn(ICONST_M1);
            mv.visitVarInsn(ISTORE, 6);
            mv.visitVarInsn(ALOAD, 3);
            Label ifacesNonNull = new Label();
            Label afterLen = new Label();
            mv.visitJumpInsn(IFNONNULL, ifacesNonNull);
            mv.visitInsn(ICONST_0);
            mv.visitJumpInsn(GOTO, afterLen);
            mv.visitLabel(ifacesNonNull);
            mv.visitVarInsn(ALOAD, 3);
            mv.visitInsn(ARRAYLENGTH);
            mv.visitLabel(afterLen);
            mv.visitVarInsn(ISTORE, 7);

            Label loopStart = new Label();
            Label loopEnd = new Label();
            mv.visitLabel(loopStart);
            mv.visitVarInsn(ILOAD, 6);
            mv.visitVarInsn(ILOAD, 7);
            mv.visitJumpInsn(IF_ICMPGE, loopEnd);

            // String parent = (idx < 0) ? superName : interfaces[idx];
            mv.visitVarInsn(ILOAD, 6);
            Label pickIface = new Label();
            Label gotParent = new Label();
            mv.visitJumpInsn(IFGE, pickIface);
            mv.visitVarInsn(ALOAD, 2);
            mv.visitJumpInsn(GOTO, gotParent);
            mv.visitLabel(pickIface);
            mv.visitVarInsn(ALOAD, 3);
            mv.visitVarInsn(ILOAD, 6);
            mv.visitInsn(AALOAD);
            mv.visitLabel(gotParent);
            mv.visitVarInsn(ASTORE, 8); // parent

            mv.visitVarInsn(ALOAD, 8);
            Label loopNext = new Label();
            mv.visitJumpInsn(IFNULL, loopNext);

            // if (!fieldNameMaps.containsKey(parent)) findAndMergeSuperMaps(parent);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET_REMAPPER, "fieldNameMaps", "Ljava/util/Map;");
            mv.visitVarInsn(ALOAD, 8);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "containsKey", "(Ljava/lang/Object;)Z", true);
            Label parentReady = new Label();
            mv.visitJumpInsn(IFNE, parentReady);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitVarInsn(ALOAD, 8);
            mv.visitMethodInsn(INVOKESPECIAL, TARGET_REMAPPER, "findAndMergeSuperMaps", "(Ljava/lang/String;)V", false);

            mv.visitLabel(parentReady);
            // Map pm = methodNameMaps.get(parent);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET_REMAPPER, "methodNameMaps", "Ljava/util/Map;");
            mv.visitVarInsn(ALOAD, 8);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
            mv.visitTypeInsn(CHECKCAST, "java/util/Map");
            mv.visitVarInsn(ASTORE, 9);
            mv.visitVarInsn(ALOAD, 9);
            Label checkPF = new Label();
            mv.visitJumpInsn(IFNULL, checkPF);
            mv.visitVarInsn(ALOAD, 9);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "isEmpty", "()Z", true);
            mv.visitJumpInsn(IFNE, checkPF);
            mv.visitVarInsn(ALOAD, 4);
            Label putPM = new Label();
            mv.visitJumpInsn(IFNONNULL, putPM);
            mv.visitTypeInsn(NEW, "java/util/HashMap");
            mv.visitInsn(DUP);
            mv.visitMethodInsn(INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false);
            mv.visitVarInsn(ASTORE, 4);
            mv.visitLabel(putPM);
            mv.visitVarInsn(ALOAD, 4);
            mv.visitVarInsn(ALOAD, 9);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "putAll", "(Ljava/util/Map;)V", true);

            mv.visitLabel(checkPF);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET_REMAPPER, "fieldNameMaps", "Ljava/util/Map;");
            mv.visitVarInsn(ALOAD, 8);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
            mv.visitTypeInsn(CHECKCAST, "java/util/Map");
            mv.visitVarInsn(ASTORE, 10);
            mv.visitVarInsn(ALOAD, 10);
            mv.visitJumpInsn(IFNULL, loopNext);
            mv.visitVarInsn(ALOAD, 10);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "isEmpty", "()Z", true);
            mv.visitJumpInsn(IFNE, loopNext);
            mv.visitVarInsn(ALOAD, 5);
            Label putPF = new Label();
            mv.visitJumpInsn(IFNONNULL, putPF);
            mv.visitTypeInsn(NEW, "java/util/HashMap");
            mv.visitInsn(DUP);
            mv.visitMethodInsn(INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false);
            mv.visitVarInsn(ASTORE, 5);
            mv.visitLabel(putPF);
            mv.visitVarInsn(ALOAD, 5);
            mv.visitVarInsn(ALOAD, 10);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "putAll", "(Ljava/util/Map;)V", true);

            mv.visitLabel(loopNext);
            mv.visitIincInsn(6, 1);
            mv.visitJumpInsn(GOTO, loopStart);

            // Also merge rawMethodMaps.get(type) and rawFieldMaps.get(type)
            mv.visitLabel(loopEnd);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET_REMAPPER, "rawMethodMaps", "Ljava/util/Map;");
            mv.visitVarInsn(ALOAD, 1);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
            mv.visitTypeInsn(CHECKCAST, "java/util/Map");
            mv.visitVarInsn(ASTORE, 9);
            mv.visitVarInsn(ALOAD, 9);
            Label checkRawF = new Label();
            mv.visitJumpInsn(IFNULL, checkRawF);
            mv.visitVarInsn(ALOAD, 9);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "isEmpty", "()Z", true);
            mv.visitJumpInsn(IFNE, checkRawF);
            mv.visitVarInsn(ALOAD, 4);
            Label putRawM = new Label();
            mv.visitJumpInsn(IFNONNULL, putRawM);
            mv.visitTypeInsn(NEW, "java/util/HashMap");
            mv.visitInsn(DUP);
            mv.visitMethodInsn(INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false);
            mv.visitVarInsn(ASTORE, 4);
            mv.visitLabel(putRawM);
            mv.visitVarInsn(ALOAD, 4);
            mv.visitVarInsn(ALOAD, 9);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "putAll", "(Ljava/util/Map;)V", true);

            mv.visitLabel(checkRawF);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET_REMAPPER, "rawFieldMaps", "Ljava/util/Map;");
            mv.visitVarInsn(ALOAD, 1);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
            mv.visitTypeInsn(CHECKCAST, "java/util/Map");
            mv.visitVarInsn(ASTORE, 10);
            mv.visitVarInsn(ALOAD, 10);
            Label storeMerged = new Label();
            mv.visitJumpInsn(IFNULL, storeMerged);
            mv.visitVarInsn(ALOAD, 10);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "isEmpty", "()Z", true);
            mv.visitJumpInsn(IFNE, storeMerged);
            mv.visitVarInsn(ALOAD, 5);
            Label putRawF = new Label();
            mv.visitJumpInsn(IFNONNULL, putRawF);
            mv.visitTypeInsn(NEW, "java/util/HashMap");
            mv.visitInsn(DUP);
            mv.visitMethodInsn(INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false);
            mv.visitVarInsn(ASTORE, 5);
            mv.visitLabel(putRawF);
            mv.visitVarInsn(ALOAD, 5);
            mv.visitVarInsn(ALOAD, 10);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "putAll", "(Ljava/util/Map;)V", true);

            // Store Collections.emptyMap() when null, else ImmutableMap.copyOf(...)
            mv.visitLabel(storeMerged);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET_REMAPPER, "methodNameMaps", "Ljava/util/Map;");
            mv.visitVarInsn(ALOAD, 1);
            mv.visitVarInsn(ALOAD, 4);
            Label mCopy = new Label();
            Label mPut = new Label();
            mv.visitJumpInsn(IFNONNULL, mCopy);
            mv.visitMethodInsn(INVOKESTATIC, "java/util/Collections", "emptyMap", "()Ljava/util/Map;", false);
            mv.visitJumpInsn(GOTO, mPut);
            mv.visitLabel(mCopy);
            mv.visitVarInsn(ALOAD, 4);
            mv.visitMethodInsn(
                    INVOKESTATIC,
                    "com/google/common/collect/ImmutableMap",
                    "copyOf",
                    "(Ljava/util/Map;)Lcom/google/common/collect/ImmutableMap;",
                    false);
            mv.visitLabel(mPut);
            mv.visitMethodInsn(
                    INVOKEINTERFACE,
                    "java/util/Map",
                    "put",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    true);
            mv.visitInsn(POP);

            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET_REMAPPER, "fieldNameMaps", "Ljava/util/Map;");
            mv.visitVarInsn(ALOAD, 1);
            mv.visitVarInsn(ALOAD, 5);
            Label fCopy = new Label();
            Label fPut = new Label();
            mv.visitJumpInsn(IFNONNULL, fCopy);
            mv.visitMethodInsn(INVOKESTATIC, "java/util/Collections", "emptyMap", "()Ljava/util/Map;", false);
            mv.visitJumpInsn(GOTO, fPut);
            mv.visitLabel(fCopy);
            mv.visitVarInsn(ALOAD, 5);
            mv.visitMethodInsn(
                    INVOKESTATIC,
                    "com/google/common/collect/ImmutableMap",
                    "copyOf",
                    "(Ljava/util/Map;)Lcom/google/common/collect/ImmutableMap;",
                    false);
            mv.visitLabel(fPut);
            mv.visitMethodInsn(
                    INVOKEINTERFACE,
                    "java/util/Map",
                    "put",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    true);
            mv.visitInsn(POP);

            // DeobfRuntimeHelper.recordMergedType(type, methodMap != null || fieldMap != null);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitVarInsn(ALOAD, 4);
            Label recordTrue = new Label();
            Label recordCall = new Label();
            mv.visitJumpInsn(IFNONNULL, recordTrue);
            mv.visitVarInsn(ALOAD, 5);
            mv.visitJumpInsn(IFNONNULL, recordTrue);
            mv.visitInsn(ICONST_0);
            mv.visitJumpInsn(GOTO, recordCall);
            mv.visitLabel(recordTrue);
            mv.visitInsn(ICONST_1);
            mv.visitLabel(recordCall);
            mv.visitMethodInsn(INVOKESTATIC, HELPER, "recordMergedType", "(Ljava/lang/String;Z)V", false);

            mv.visitInsn(RETURN);
            mv.visitMaxs(5, 11);
            mv.visitEnd();
            return true;
        }
    }
}
