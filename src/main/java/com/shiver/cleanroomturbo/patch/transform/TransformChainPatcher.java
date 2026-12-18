package com.shiver.cleanroomturbo.patch.transform;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Redirects Foundation's {@code TransformerDelegate} dispatch lambda through
 * {@code TransformChainCache.run} when the stock bytecode fingerprint matches.
 */
public final class TransformChainPatcher implements ClassPatcher, Opcodes {
    public static final String TARGET = "top/outlands/foundation/TransformerDelegate";
    private static final String STOCK = "c01a0db0308270b828a5388d248298581ddef4895af2add648e4d785bafffadd";

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isTransformDiskCacheEnabled();
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] input) {
        if (!STOCK.equals(Sha256.of(input))) {
            return null;
        }
        ClassNode owner = ClassPatcher.readTree(input);
        for (MethodNode method : owner.methods) {
            if (!method.name.equals("lambda$fillTransformerHolder$1")
                    || !method.desc.equals("(Ljava/lang/String;Ljava/lang/String;[B)[B")) {
                continue;
            }
            method.instructions.clear();
            method.tryCatchBlocks.clear();
            method.localVariables = null;
            method.instructions.add(new FieldInsnNode(
                    GETSTATIC, "top/outlands/foundation/boot/TransformerHolder", "transformers", "Ljava/util/List;"));
            for (int i = 0; i < 3; i++) {
                method.instructions.add(new VarInsnNode(ALOAD, i));
            }
            method.instructions.add(new MethodInsnNode(
                    INVOKESTATIC,
                    "com/shiver/cleanroomturbo/runtime/transform/TransformChainCache",
                    "run",
                    "(Ljava/util/List;Ljava/lang/String;Ljava/lang/String;[B)[B",
                    false));
            method.instructions.add(new InsnNode(ARETURN));
            return ClassPatcher.writeFrames(loader, owner);
        }
        return null;
    }
}
