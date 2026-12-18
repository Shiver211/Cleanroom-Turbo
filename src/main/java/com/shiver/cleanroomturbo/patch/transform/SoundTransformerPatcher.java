package com.shiver.cleanroomturbo.patch.transform;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Memoize only the three rewriting branches of the audited, stateless Cleanroom sound fix. */
public final class SoundTransformerPatcher implements ClassPatcher, Opcodes {
    public static final String TARGET = "net/minecraftforge/fml/common/asm/transformers/SoundEngineFixTransformer";
    // Cleanroom 0.6.13-alpha: these branches read only transformedName and input bytes, use
    // ClassWriter(COMPUTE_MAXS), and return fresh bytes. A different/woven implementation is not opt-in.
    private static final String STOCK_SHA256 = "ff18fbee6467f83b9e875fb57d61211c1086c337912cf7f227652c3cde8db821";
    private static final String SNAP = "com/shiver/cleanroomturbo/runtime/transform/TransformSnapshot";
    private static final String DESC = "L" + SNAP + ";";
    private static final String FIELD = "ct$lastSoundTransform";

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isTransformCacheEnabled();
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] basicClass) {
        if (!STOCK_SHA256.equals(Sha256.of(basicClass))) {
            return null;
        }
        ClassNode cn = ClassPatcher.readTree(basicClass);
        cn.fields.add(
                new FieldNode(ACC_PRIVATE | ACC_TRANSIENT | ACC_VOLATILE | ACC_SYNTHETIC, FIELD, DESC, null, null));
        for (MethodNode m : cn.methods) {
            if (!"transform".equals(m.name)) {
                continue;
            }
            int result = m.maxLocals++;
            for (AbstractInsnNode insn : m.instructions.toArray()) {
                if (insn instanceof TypeInsnNode t && t.getOpcode() == NEW && t.desc.endsWith("/ClassNode")) {
                    // After the stock name switch: unrelated classes still return the original reference without a
                    // lookup.
                    InsnList pre = new InsnList();
                    LabelNode miss = new LabelNode();
                    pre.add(new VarInsnNode(ALOAD, 0));
                    pre.add(new FieldInsnNode(GETFIELD, TARGET, FIELD, DESC));
                    pre.add(new VarInsnNode(ALOAD, 0));
                    pre.add(new LdcInsnNode(STOCK_SHA256));
                    pre.add(new VarInsnNode(ALOAD, 2));
                    pre.add(new VarInsnNode(ALOAD, 3));
                    pre.add(new MethodInsnNode(
                            INVOKESTATIC,
                            SNAP,
                            "lookup",
                            "(" + DESC + "Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B)[B",
                            false));
                    pre.add(new InsnNode(DUP));
                    pre.add(new JumpInsnNode(IFNULL, miss));
                    pre.add(new InsnNode(ARETURN));
                    pre.add(miss);
                    pre.add(new InsnNode(POP));
                    pre.add(new VarInsnNode(ALOAD, 3));
                    pre.add(new MethodInsnNode(INVOKESTATIC, SNAP, "detach", "([B)[B", false));
                    pre.add(new VarInsnNode(ASTORE, 3));
                    m.instructions.insertBefore(insn, pre);
                } else if (insn instanceof MethodInsnNode call
                        && call.owner.endsWith("/ClassWriter")
                        && "toByteArray".equals(call.name)) {
                    InsnList save = new InsnList();
                    save.add(new InsnNode(DUP));
                    save.add(new VarInsnNode(ASTORE, result));
                    save.add(new VarInsnNode(ALOAD, 0));
                    save.add(new VarInsnNode(ALOAD, 0));
                    save.add(new LdcInsnNode(STOCK_SHA256));
                    save.add(new VarInsnNode(ALOAD, 2));
                    save.add(new VarInsnNode(ALOAD, 3));
                    save.add(new VarInsnNode(ALOAD, result));
                    save.add(new MethodInsnNode(
                            INVOKESTATIC,
                            SNAP,
                            "store",
                            "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B[B)" + DESC,
                            false));
                    save.add(new FieldInsnNode(PUTFIELD, TARGET, FIELD, DESC));
                    m.instructions.insert(insn, save);
                }
            }
        }
        return ClassPatcher.writeFrames(loader, cn);
    }
}
