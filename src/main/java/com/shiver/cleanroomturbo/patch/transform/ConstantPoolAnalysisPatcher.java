package com.shiver.cleanroomturbo.patch.transform;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/** Actinium 的全局扫描只调用同 JAR 内的纯常量池解析器，不缓存重定向或调试回调。 */
public final class ConstantPoolAnalysisPatcher implements ClassPatcher, Opcodes {
    public static final String TARGET = "com/gtnewhorizons/angelica/glsm/redirect/GLSMRedirector";
    private static final String SHA = "5bef8e212a18254bc9dafe9c13bdbdd4ad5e8cb2371ed9cca933b08d9c6b3fa7";
    private static final String CACHE = "com/shiver/cleanroomturbo/runtime/transform/PersistentBooleanCache";
    @Override public String targetInternalName() { return TARGET; }
    @Override public boolean isEnabled() {
        // 没有对应模组时不加入待处理目标，保持 javaagent 完成后自动卸载的行为。
        boolean present = java.nio.file.Files.isRegularFile(java.nio.file.Path.of("mods/Actinium-beta-0.1.1-9d3e046a.jar"));
        return TurboConfig.isTransformCacheEnabled()
                && Boolean.parseBoolean(System.getProperty("cleanroomturbo.classAnalysisCache", Boolean.toString(present)));
    }

    @Override public byte[] patch(ClassLoader loader, byte[] input) {
        if (!SHA.equals(Sha256.of(input))) return null;
        ClassNode owner = ClassPatcher.readTree(input);
        for (MethodNode method : owner.methods) {
            if (!method.name.equals("shouldTransform") || !method.desc.equals("([B)Z")) continue;
            int result = method.maxLocals++;
            for (var instruction : method.instructions.toArray()) if (instruction.getOpcode() == IRETURN) {
                var save = new MethodNode();
                save.visitVarInsn(ISTORE, result);
                save.visitVarInsn(ALOAD, 0); save.visitLdcInsn(SHA); save.visitVarInsn(ALOAD, 1); save.visitVarInsn(ILOAD, result);
                save.visitMethodInsn(INVOKESTATIC, CACHE, "store", "(Ljava/lang/Object;Ljava/lang/String;[BZ)V", false);
                save.visitVarInsn(ILOAD, result);
                method.instructions.insertBefore(instruction, save.instructions);
            }
            var prefix = new InsnList(); var miss = new LabelNode();
            prefix.add(new VarInsnNode(ALOAD, 0)); prefix.add(new LdcInsnNode(SHA)); prefix.add(new VarInsnNode(ALOAD, 1));
            prefix.add(new MethodInsnNode(INVOKESTATIC, CACHE, "lookup", "(Ljava/lang/Object;Ljava/lang/String;[B)I", false));
            prefix.add(new InsnNode(DUP)); prefix.add(new JumpInsnNode(IFLT, miss)); prefix.add(new InsnNode(IRETURN));
            prefix.add(miss); prefix.add(new InsnNode(POP));
            method.instructions.insert(prefix);
            return ClassPatcher.writeFrames(loader, owner);
        }
        return null;
    }
}
