package com.shiver.cleanroomturbo.patch.mixin;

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
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Patches {@code org.spongepowered.asm.mixin.transformer.MixinProcessor} to use
 * {@code MixinTargetIndex} in {@code couldTransformClass} instead of linearly scanning
 * every {@code MixinConfig} twice per class.
 */
public final class MixinProcessorPatcher implements ClassPatcher, Opcodes {

    public static final String TARGET = "org/spongepowered/asm/mixin/transformer/MixinProcessor";
    private static final String INDEX_CLASS = "com/shiver/cleanroomturbo/runtime/mixin/MixinTargetIndex";
    private static final String EPOCH_FIELD = "ct$configEpoch";

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isCleanmixEnabled();
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] basicClass) {
        ClassNode cn = ClassPatcher.readTree(basicClass);

        boolean hasConfigs = false;
        boolean hasErrorState = false;
        boolean hasLock = false;
        boolean hasCoprocessors = false;
        for (FieldNode fn : cn.fields) {
            if ("configs".equals(fn.name)) {
                hasConfigs = true;
            } else if ("errorState".equals(fn.name)) {
                hasErrorState = true;
            } else if ("lock".equals(fn.name)) {
                hasLock = true;
            } else if ("coprocessors".equals(fn.name)) {
                hasCoprocessors = true;
            }
        }
        if (!hasConfigs || !hasErrorState || !hasLock || !hasCoprocessors) {
            TurboConfig.warn("MixinProcessor field mismatch; skipping MixinProcessor patch");
            return null;
        }

        cn.visitField(ACC_PRIVATE | ACC_VOLATILE, EPOCH_FIELD, "I", null, null);

        boolean patchedCould = false;
        boolean patchedPrepare = false;
        for (MethodNode mn : cn.methods) {
            if ("couldTransformClass".equals(mn.name)
                    && "(Lorg/spongepowered/asm/mixin/MixinEnvironment;Ljava/lang/String;)Z".equals(mn.desc)) {
                patchedCould = rewriteCouldTransformClass(mn);
            } else if ("prepareBatch".equals(mn.name)) {
                bumpEpochOnExit(mn);
                patchedPrepare = true;
            }
        }

        if (!patchedCould || !patchedPrepare) {
            TurboConfig.warn("MixinProcessor method mismatch; skipping MixinProcessor patch");
            return null;
        }
        TurboConfig.debugLog("Patched " + TARGET);
        return ClassPatcher.writeFrames(loader, cn);
    }

    private static void bumpEpochOnExit(MethodNode mn) {
        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            int op = insn.getOpcode();
            if (op == RETURN || op == IRETURN || op == ARETURN) {
                InsnList bump = new InsnList();
                bump.add(new VarInsnNode(ALOAD, 0));
                bump.add(new InsnNode(DUP));
                bump.add(new FieldInsnNode(GETFIELD, TARGET, EPOCH_FIELD, "I"));
                bump.add(new InsnNode(ICONST_1));
                bump.add(new InsnNode(IADD));
                bump.add(new FieldInsnNode(PUTFIELD, TARGET, EPOCH_FIELD, "I"));
                mn.instructions.insertBefore(insn, bump);
            }
        }
    }

    private static boolean rewriteCouldTransformClass(MethodNode mn) {
        mn.instructions.clear();
        mn.tryCatchBlocks.clear();
        mn.localVariables = null;

        MethodVisitor mv = mn;
        mv.visitCode();

        Label tryStart = new Label();
        Label tryEnd = new Label();
        Label catchHandler = new Label();
        mv.visitTryCatchBlock(tryStart, tryEnd, catchHandler, null);

        // if (environment != MixinEnvironment.getCurrentEnvironment()) throw new MixinException(...)
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(
                INVOKESTATIC,
                "org/spongepowered/asm/mixin/MixinEnvironment",
                "getCurrentEnvironment",
                "()Lorg/spongepowered/asm/mixin/MixinEnvironment;",
                false);
        Label envOk = new Label();
        mv.visitJumpInsn(IF_ACMPEQ, envOk);
        mv.visitTypeInsn(NEW, "org/spongepowered/asm/mixin/throwables/MixinException");
        mv.visitInsn(DUP);
        mv.visitLdcInsn("Current environment must match the supplied environment");
        mv.visitMethodInsn(
                INVOKESPECIAL,
                "org/spongepowered/asm/mixin/throwables/MixinException",
                "<init>",
                "(Ljava/lang/String;)V",
                false);
        mv.visitInsn(ATHROW);

        // if (name == null || this.errorState) return false;
        mv.visitLabel(envOk);
        mv.visitVarInsn(ALOAD, 2);
        Label checkErr = new Label();
        mv.visitJumpInsn(IFNULL, checkErr);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "errorState", "Z");
        Label doPrepare = new Label();
        mv.visitJumpInsn(IFEQ, doPrepare);
        mv.visitLabel(checkErr);
        mv.visitInsn(ICONST_0);
        mv.visitInsn(IRETURN);

        // this.lockAndPrepare(environment, name);
        mv.visitLabel(doPrepare);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitVarInsn(ALOAD, 2);
        mv.visitMethodInsn(
                INVOKESPECIAL,
                TARGET,
                "lockAndPrepare",
                "(Lorg/spongepowered/asm/mixin/MixinEnvironment;Ljava/lang/String;)Z",
                false);
        mv.visitInsn(POP);

        // try {
        mv.visitLabel(tryStart);
        // if (coprocessors.processingCouldTransform(name)) return true;
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(
                GETFIELD, TARGET, "coprocessors", "Lorg/spongepowered/asm/mixin/transformer/MixinCoprocessors;");
        mv.visitVarInsn(ALOAD, 2);
        mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "org/spongepowered/asm/mixin/transformer/MixinCoprocessors",
                "processingCouldTransform",
                "(Ljava/lang/String;)Z",
                false);
        Label checkIndex = new Label();
        mv.visitJumpInsn(IFEQ, checkIndex);
        mv.visitInsn(ICONST_1);
        mv.visitVarInsn(ISTORE, 3);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "lock", "Lorg/spongepowered/asm/util/ReEntranceLock;");
        mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "org/spongepowered/asm/util/ReEntranceLock",
                "pop",
                "()Lorg/spongepowered/asm/util/ReEntranceLock;",
                false);
        mv.visitInsn(POP);
        mv.visitVarInsn(ILOAD, 3);
        mv.visitInsn(IRETURN);

        // Fast indexed check vs fallback
        mv.visitLabel(checkIndex);
        mv.visitMethodInsn(INVOKESTATIC, INDEX_CLASS, "canUseIndex", "()Z", false);
        Label fallbackLoops = new Label();
        mv.visitJumpInsn(IFEQ, fallbackLoops);

        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "configs", "Ljava/util/List;");
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, EPOCH_FIELD, "I");
        mv.visitVarInsn(ALOAD, 2);
        mv.visitMethodInsn(
                INVOKESTATIC,
                INDEX_CLASS,
                "matchesAnyConfig",
                "(Ljava/lang/Object;Ljava/util/List;ILjava/lang/String;)Z",
                false);
        mv.visitVarInsn(ISTORE, 3);
        // Re-check canUseIndex in case reflection disabled itself mid-call
        mv.visitMethodInsn(INVOKESTATIC, INDEX_CLASS, "canUseIndex", "()Z", false);
        mv.visitJumpInsn(IFEQ, fallbackLoops);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "lock", "Lorg/spongepowered/asm/util/ReEntranceLock;");
        mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "org/spongepowered/asm/util/ReEntranceLock",
                "pop",
                "()Lorg/spongepowered/asm/util/ReEntranceLock;",
                false);
        mv.visitInsn(POP);
        mv.visitVarInsn(ILOAD, 3);
        mv.visitInsn(IRETURN);

        // Fallback loops if index disabled
        mv.visitLabel(fallbackLoops);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "configs", "Ljava/util/List;");
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "iterator", "()Ljava/util/Iterator;", true);
        mv.visitVarInsn(ASTORE, 4);
        Label loop1 = new Label();
        Label loop1End = new Label();
        mv.visitLabel(loop1);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true);
        mv.visitJumpInsn(IFEQ, loop1End);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true);
        mv.visitTypeInsn(CHECKCAST, "org/spongepowered/asm/mixin/transformer/MixinConfig");
        mv.visitVarInsn(ALOAD, 2);
        mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "org/spongepowered/asm/mixin/transformer/MixinConfig",
                "packageMatch",
                "(Ljava/lang/String;)Z",
                false);
        mv.visitJumpInsn(IFEQ, loop1);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "lock", "Lorg/spongepowered/asm/util/ReEntranceLock;");
        mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "org/spongepowered/asm/util/ReEntranceLock",
                "pop",
                "()Lorg/spongepowered/asm/util/ReEntranceLock;",
                false);
        mv.visitInsn(POP);
        mv.visitInsn(ICONST_1);
        mv.visitInsn(IRETURN);

        mv.visitLabel(loop1End);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "configs", "Ljava/util/List;");
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "iterator", "()Ljava/util/Iterator;", true);
        mv.visitVarInsn(ASTORE, 4);
        Label loop2 = new Label();
        Label loop2End = new Label();
        mv.visitLabel(loop2);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true);
        mv.visitJumpInsn(IFEQ, loop2End);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true);
        mv.visitTypeInsn(CHECKCAST, "org/spongepowered/asm/mixin/transformer/MixinConfig");
        mv.visitVarInsn(ALOAD, 2);
        mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "org/spongepowered/asm/mixin/transformer/MixinConfig",
                "hasMixinsFor",
                "(Ljava/lang/String;)Z",
                false);
        mv.visitJumpInsn(IFEQ, loop2);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "lock", "Lorg/spongepowered/asm/util/ReEntranceLock;");
        mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "org/spongepowered/asm/util/ReEntranceLock",
                "pop",
                "()Lorg/spongepowered/asm/util/ReEntranceLock;",
                false);
        mv.visitInsn(POP);
        mv.visitInsn(ICONST_1);
        mv.visitInsn(IRETURN);

        mv.visitLabel(loop2End);
        mv.visitLabel(tryEnd);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "lock", "Lorg/spongepowered/asm/util/ReEntranceLock;");
        mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "org/spongepowered/asm/util/ReEntranceLock",
                "pop",
                "()Lorg/spongepowered/asm/util/ReEntranceLock;",
                false);
        mv.visitInsn(POP);
        mv.visitInsn(ICONST_0);
        mv.visitInsn(IRETURN);

        // finally handler
        mv.visitLabel(catchHandler);
        mv.visitVarInsn(ASTORE, 5);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "lock", "Lorg/spongepowered/asm/util/ReEntranceLock;");
        mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "org/spongepowered/asm/util/ReEntranceLock",
                "pop",
                "()Lorg/spongepowered/asm/util/ReEntranceLock;",
                false);
        mv.visitInsn(POP);
        mv.visitVarInsn(ALOAD, 5);
        mv.visitInsn(ATHROW);

        mv.visitMaxs(5, 6);
        mv.visitEnd();
        return true;
    }
}
