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
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Patches {@code org.spongepowered.asm.mixin.transformer.MixinInfo$State} so its {@code classNode}
 * field can be safely cleared after all target classes are applied and lazily reloaded via
 * {@code MixinInfo.loadMixinClass(String)} if accessed again later.
 */
public final class MixinInfoStatePatcher implements ClassPatcher, Opcodes {

    public static final String TARGET = "org/spongepowered/asm/mixin/transformer/MixinInfo$State";
    private static final String MIXIN_INFO_DESC = "Lorg/spongepowered/asm/mixin/transformer/MixinInfo;";
    private static final String MIXIN_CLASS_NODE_DESC =
            "Lorg/spongepowered/asm/mixin/transformer/MixinInfo$MixinClassNode;";
    private static final String CLEANER_CLASS = "com/shiver/cleanroomturbo/runtime/mixin/MixinMetadataCleaner";
    public static final String ENSURE_METHOD = "ct$ensureClassNode";

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isCleanmixMemoryEnabled();
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] basicClass) {
        ClassNode cn = ClassPatcher.readTree(basicClass);

        // Avoid compile-time constant folding so Shadow relocation of org.objectweb.asm does not rewrite descriptors.
        String asmClassNodeInternal = String.join("/", "org", "objectweb", "asm", "tree", "ClassNode");
        String asmClassNodeDesc = "L" + asmClassNodeInternal + ";";
        String getClassNodeDesc = "()" + asmClassNodeDesc;

        FieldNode classNodeField = null;
        boolean hasOuterThis = false;
        for (FieldNode fn : cn.fields) {
            if ("classNode".equals(fn.name) && asmClassNodeDesc.equals(fn.desc)) {
                classNodeField = fn;
            } else if ("this$0".equals(fn.name) && MIXIN_INFO_DESC.equals(fn.desc)) {
                hasOuterThis = true;
            }
        }
        if (classNodeField == null || !hasOuterThis) {
            TurboConfig.warn("MixinInfo$State field mismatch; skipping MixinInfo$State patch");
            return null;
        }

        MethodNode getClassNodeMethod = null;
        MethodNode createClassNodeMethod = null;
        for (MethodNode mn : cn.methods) {
            if ("getClassNode".equals(mn.name) && getClassNodeDesc.equals(mn.desc)) {
                getClassNodeMethod = mn;
            } else if ("createClassNode".equals(mn.name) && ("(I)" + MIXIN_CLASS_NODE_DESC).equals(mn.desc)) {
                createClassNodeMethod = mn;
            }
        }
        if (getClassNodeMethod == null || createClassNodeMethod == null) {
            TurboConfig.warn("MixinInfo$State method mismatch; skipping MixinInfo$State patch");
            return null;
        }

        // Make classNode mutable & volatile so post-startup eviction and lazy reload are thread-safe.
        classNodeField.access = (classNodeField.access & ~ACC_FINAL) | ACC_VOLATILE;

        // Add private ClassNode ct$ensureClassNode():
        //   ClassNode cn = this.classNode;
        //   if (cn != null) return cn;
        //   return (ClassNode) MixinMetadataCleaner.reloadClassNode(this, this.this$0);
        // Double-checked locking and field write-back happen inside reloadClassNode under synchronized(mixinInfo).
        if (cn.methods.stream().noneMatch(m -> ENSURE_METHOD.equals(m.name))) {
            MethodVisitor mv = cn.visitMethod(ACC_PRIVATE, ENSURE_METHOD, getClassNodeDesc, null, null);
            mv.visitCode();
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET, "classNode", asmClassNodeDesc);
            mv.visitVarInsn(ASTORE, 1);
            mv.visitVarInsn(ALOAD, 1);
            Label reload = new Label();
            mv.visitJumpInsn(IFNULL, reload);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitInsn(ARETURN);

            mv.visitLabel(reload);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET, "this$0", MIXIN_INFO_DESC);
            mv.visitMethodInsn(
                    INVOKESTATIC,
                    CLEANER_CLASS,
                    "reloadClassNode",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    false);
            mv.visitTypeInsn(CHECKCAST, asmClassNodeInternal);
            mv.visitInsn(ARETURN);
            mv.visitMaxs(2, 2);
            mv.visitEnd();
        }

        // Rewrite getClassNode() -> return this.ct$ensureClassNode();
        getClassNodeMethod.instructions.clear();
        getClassNodeMethod.tryCatchBlocks.clear();
        getClassNodeMethod.localVariables = null;
        getClassNodeMethod.visitCode();
        getClassNodeMethod.visitVarInsn(ALOAD, 0);
        getClassNodeMethod.visitMethodInsn(INVOKESPECIAL, TARGET, ENSURE_METHOD, getClassNodeDesc, false);
        getClassNodeMethod.visitInsn(ARETURN);
        getClassNodeMethod.visitMaxs(1, 1);
        getClassNodeMethod.visitEnd();

        // Replace GETFIELD MixinInfo$State.classNode in createClassNode(int) with INVOKESPECIAL ct$ensureClassNode().
        int replaced = 0;
        for (AbstractInsnNode insn : createClassNodeMethod.instructions.toArray()) {
            if (insn.getOpcode() == GETFIELD
                    && insn instanceof FieldInsnNode fin
                    && TARGET.equals(fin.owner)
                    && "classNode".equals(fin.name)
                    && asmClassNodeDesc.equals(fin.desc)) {
                createClassNodeMethod.instructions.set(
                        fin, new MethodInsnNode(INVOKESPECIAL, TARGET, ENSURE_METHOD, getClassNodeDesc, false));
                replaced++;
            }
        }
        if (replaced == 0) {
            TurboConfig.warn("MixinInfo$State.createClassNode did not read classNode; skipping patch");
            return null;
        }

        TurboConfig.debugLog("Patched " + TARGET);
        return ClassPatcher.writeFrames(loader, cn);
    }
}
