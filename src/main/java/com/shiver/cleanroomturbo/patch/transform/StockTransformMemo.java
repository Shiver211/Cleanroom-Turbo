package com.shiver.cleanroomturbo.patch.transform;

import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Only for fingerprinted transformers with a single ClassReader and a fresh ClassWriter result. */
final class StockTransformMemo implements Opcodes {
    private static final String CACHE = "com/shiver/cleanroomturbo/runtime/transform/TransformSnapshotCache";
    private static final String CACHE_DESC = "L" + CACHE + ";";
    static final String RULE = CACHE + "$RuleState";
    static final String RULES = "[L" + RULE + ";";
    private static final String ASM = String.join("/", "org", "objectweb", "asm"); // do not relocate game ASM names

    private StockTransformMemo() {}

    static boolean add(
            ClassNode owner,
            MethodNode m,
            AbstractInsnNode start,
            String field,
            String ruleMethod,
            String restoreMethod,
            String implementation) {
        return add(owner, m, start, field, ruleMethod, restoreMethod, implementation, 2);
    }

    static boolean add(
            ClassNode owner,
            MethodNode m,
            AbstractInsnNode start,
            String field,
            String ruleMethod,
            String restoreMethod,
            String implementation,
            int targetSlot) {
        VarInsnNode readerInput = null;
        MethodInsnNode output = null;
        for (var insn : m.instructions) {
            if (!(insn instanceof MethodInsnNode call)) {
                continue;
            }
            if (call.owner.equals(ASM + "/ClassReader")
                    && call.name.equals("<init>")
                    && call.desc.equals("([B)V")
                    && call.getPrevious() instanceof VarInsnNode v
                    && v.getOpcode() == ALOAD
                    && v.var == 3) {
                readerInput = v;
            }
            if (call.owner.equals(ASM + "/ClassWriter")
                    && call.name.equals("toByteArray")
                    && call.desc.equals("()[B")) {
                output = call;
            }
        }
        if (readerInput == null || output == null) {
            return false;
        }
        owner.fields.add(new FieldNode(
                ACC_PRIVATE | ACC_TRANSIENT | ACC_VOLATILE | ACC_SYNTHETIC, field, CACHE_DESC, null, null));
        int input = m.maxLocals++;
        int rules = m.maxLocals++;
        int result = m.maxLocals++;
        var pre = new MethodNode();
        Label miss = new Label();
        Label proceed = new Label();
        pre.visitVarInsn(ALOAD, 3);
        pre.visitVarInsn(ASTORE, input);
        loadRules(pre, owner.name, ruleMethod, targetSlot);
        pre.visitVarInsn(ASTORE, rules);
        pre.visitVarInsn(ALOAD, rules);
        pre.visitJumpInsn(IFNULL, proceed); // AT debug mode: preserve logging and skip cache work
        pre.visitVarInsn(ALOAD, 0);
        pre.visitFieldInsn(GETFIELD, owner.name, field, CACHE_DESC);
        pre.visitVarInsn(ALOAD, 0);
        pre.visitLdcInsn(implementation);
        pre.visitVarInsn(ALOAD, targetSlot);
        pre.visitVarInsn(ALOAD, 3);
        pre.visitVarInsn(ALOAD, rules);
        pre.visitMethodInsn(
                INVOKESTATIC,
                CACHE,
                "lookup",
                "(" + CACHE_DESC + "Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B" + RULES + ")[B",
                false);
        pre.visitInsn(DUP);
        pre.visitJumpInsn(IFNULL, miss);
        if (restoreMethod != null) {
            pre.visitVarInsn(ASTORE, result);
            pre.visitVarInsn(ALOAD, 0);
            pre.visitVarInsn(ALOAD, targetSlot);
            pre.visitVarInsn(ALOAD, rules);
            pre.visitMethodInsn(INVOKESPECIAL, owner.name, restoreMethod, "(Ljava/lang/String;" + RULES + ")V", false);
            pre.visitVarInsn(ALOAD, result);
        }
        pre.visitInsn(ARETURN);
        pre.visitLabel(miss);
        pre.visitInsn(POP);
        pre.visitVarInsn(ALOAD, 3);
        pre.visitMethodInsn(
                INVOKESTATIC,
                "com/shiver/cleanroomturbo/runtime/transform/TransformSnapshot",
                "detach",
                "([B)[B",
                false);
        pre.visitVarInsn(ASTORE, input);
        pre.visitLabel(proceed);
        m.instructions.insertBefore(start, pre.instructions);
        readerInput.var = input; // only the reader gets the copy; stock no-op returns retain input identity

        var save = new MethodNode();
        Label done = new Label();
        save.visitVarInsn(ASTORE, result);
        save.visitVarInsn(ALOAD, rules);
        save.visitJumpInsn(IFNULL, done);
        save.visitVarInsn(ALOAD, 0);
        save.visitInsn(DUP);
        save.visitFieldInsn(GETFIELD, owner.name, field, CACHE_DESC);
        save.visitVarInsn(ALOAD, 0);
        save.visitLdcInsn(implementation);
        save.visitVarInsn(ALOAD, targetSlot);
        save.visitVarInsn(ALOAD, input);
        save.visitVarInsn(ALOAD, result);
        save.visitVarInsn(ALOAD, rules);
        loadRules(save, owner.name, ruleMethod, targetSlot);
        save.visitMethodInsn(
                INVOKESTATIC,
                CACHE,
                "store",
                "(" + CACHE_DESC + "Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B[B" + RULES + RULES + ")"
                        + CACHE_DESC,
                false);
        save.visitFieldInsn(PUTFIELD, owner.name, field, CACHE_DESC);
        save.visitLabel(done);
        save.visitVarInsn(ALOAD, result);
        m.instructions.insert(output, save.instructions);
        return true;
    }

    private static void loadRules(MethodNode m, String owner, String ruleMethod, int targetSlot) {
        if (ruleMethod == null) {
            m.visitFieldInsn(GETSTATIC, CACHE, "NO_RULES", RULES);
        } else {
            m.visitVarInsn(ALOAD, 0);
            m.visitVarInsn(ALOAD, targetSlot);
            m.visitMethodInsn(INVOKESPECIAL, owner, ruleMethod, "(Ljava/lang/String;)" + RULES, false);
        }
    }
}
