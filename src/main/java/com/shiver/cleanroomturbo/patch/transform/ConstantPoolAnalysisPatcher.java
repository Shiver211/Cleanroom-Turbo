package com.shiver.cleanroomturbo.patch.transform;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Memoizes {@code GLSMRedirector#shouldTransform(byte[])} across launches via {@code PersistentBooleanCache}
 * when the exact Angelica implementation fingerprint matches.
 */
public final class ConstantPoolAnalysisPatcher implements ClassPatcher, Opcodes {
    public static final String TARGET = "com/gtnewhorizons/angelica/glsm/redirect/GLSMRedirector";
    private static final String SHA = "5bef8e212a18254bc9dafe9c13bdbdd4ad5e8cb2371ed9cca933b08d9c6b3fa7";
    private static final String CACHE = "com/shiver/cleanroomturbo/runtime/transform/PersistentBooleanCache";

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isOptional() {
        return true;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isTransformCacheEnabled()
                && Boolean.parseBoolean(System.getProperty("cleanroomturbo.classAnalysisCache", "true"));
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] input) {
        if (!SHA.equals(Sha256.of(input))) {
            return null;
        }
        ClassNode owner = ClassPatcher.readTree(input);
        for (MethodNode method : owner.methods) {
            if (!method.name.equals("shouldTransform") || !method.desc.equals("([B)Z")) {
                continue;
            }
            int result = method.maxLocals++;

            // Persist the boolean result before every IRETURN.
            for (var instruction : method.instructions.toArray()) {
                if (instruction.getOpcode() == IRETURN) {
                    var save = new MethodNode();
                    save.visitVarInsn(ISTORE, result);
                    save.visitVarInsn(ALOAD, 0);
                    save.visitLdcInsn(SHA);
                    save.visitVarInsn(ALOAD, 1);
                    save.visitVarInsn(ILOAD, result);
                    save.visitMethodInsn(
                            INVOKESTATIC, CACHE, "store", "(Ljava/lang/Object;Ljava/lang/String;[BZ)V", false);
                    save.visitVarInsn(ILOAD, result);
                    method.instructions.insertBefore(instruction, save.instructions);
                }
            }

            // Check the persistent boolean cache on method entry.
            var prefix = new InsnList();
            var miss = new LabelNode();
            prefix.add(new VarInsnNode(ALOAD, 0));
            prefix.add(new LdcInsnNode(SHA));
            prefix.add(new VarInsnNode(ALOAD, 1));
            prefix.add(new MethodInsnNode(
                    INVOKESTATIC, CACHE, "lookup", "(Ljava/lang/Object;Ljava/lang/String;[B)I", false));
            prefix.add(new InsnNode(DUP));
            prefix.add(new JumpInsnNode(IFLT, miss));
            prefix.add(new InsnNode(IRETURN));
            prefix.add(miss);
            prefix.add(new InsnNode(POP));
            method.instructions.insert(prefix);
            return ClassPatcher.writeFrames(loader, owner);
        }
        return null;
    }
}
