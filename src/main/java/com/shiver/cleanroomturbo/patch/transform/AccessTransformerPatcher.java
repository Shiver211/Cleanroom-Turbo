package com.shiver.cleanroomturbo.patch.transform;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Memoizes the audited stock Cleanroom 0.6.13-alpha {@code AccessTransformer.transform}
 * per transformer instance when {@code DEBUG == false}, keyed by exact {@code modifiers.get(transformedName)}
 * snapshot and detached input bytes. Eliminates duplicate AT ClassNode rewrites across Mixin
 * inspection ({@code FoundationBytecodeProvider.applyTransformers}) and class loading.
 */
public final class AccessTransformerPatcher implements ClassPatcher, Opcodes {
    public static final String TARGET = "net/minecraftforge/fml/common/asm/transformers/AccessTransformer";
    private static final String STOCK_SHA256 = "e343b4cb8ea8b33909b7c60947ffa62e094946637ff81ac250196478700ed331";
    private static final String MODIFIER = TARGET + "$Modifier";
    private static final String RULE_METHOD = "ct$ruleStates";
    private static final String RESTORE_METHOD = "ct$restoreRuleStates";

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
        for (var m : cn.methods) {
            if (!"transform".equals(m.name) || !"(Ljava/lang/String;Ljava/lang/String;[B)[B".equals(m.desc)) {
                continue;
            }
            for (var insn : m.instructions) {
                // The stock null and modifiers.containsKey checks have already run here.
                if (insn instanceof FieldInsnNode f
                        && f.getOpcode() == GETSTATIC
                        && f.owner.equals(TARGET)
                        && f.name.equals("DEBUG")) {
                    if (!StockTransformMemo.add(cn, m, f, "ct$atMemo", RULE_METHOD, RESTORE_METHOD, STOCK_SHA256)) {
                        return null;
                    }
                    cn.methods.add(ruleStates());
                    cn.methods.add(restoreRuleStates());
                    return ClassPatcher.writeFrames(loader, cn);
                }
            }
        }
        return null;
    }

    /** Emit inside AccessTransformer so its package-private Modifier needs no reflective access. */
    private static MethodNode ruleStates() {
        var m = new MethodNode(
                ACC_PRIVATE | ACC_SYNTHETIC,
                RULE_METHOD,
                "(Ljava/lang/String;)" + StockTransformMemo.RULES,
                null,
                null);
        Label enabled = new Label();
        Label loop = new Label();
        Label end = new Label();
        m.visitFieldInsn(GETSTATIC, TARGET, "DEBUG", "Z");
        m.visitJumpInsn(IFEQ, enabled);
        m.visitInsn(ACONST_NULL);
        m.visitInsn(ARETURN);
        m.visitLabel(enabled);
        m.visitVarInsn(ALOAD, 0);
        m.visitFieldInsn(GETFIELD, TARGET, "modifiers", "Lcom/google/common/collect/Multimap;");
        m.visitVarInsn(ALOAD, 1);
        m.visitMethodInsn(
                INVOKEINTERFACE,
                "com/google/common/collect/Multimap",
                "get",
                "(Ljava/lang/Object;)Ljava/util/Collection;",
                true);
        m.visitInsn(DUP);
        m.visitMethodInsn(INVOKEINTERFACE, "java/util/Collection", "size", "()I", true);
        m.visitTypeInsn(ANEWARRAY, StockTransformMemo.RULE);
        m.visitVarInsn(ASTORE, 2);
        m.visitMethodInsn(INVOKEINTERFACE, "java/util/Collection", "iterator", "()Ljava/util/Iterator;", true);
        m.visitVarInsn(ASTORE, 3);
        m.visitInsn(ICONST_0);
        m.visitVarInsn(ISTORE, 4);
        m.visitLabel(loop);
        m.visitVarInsn(ALOAD, 3);
        m.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true);
        m.visitJumpInsn(IFEQ, end);
        m.visitVarInsn(ALOAD, 3);
        m.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true);
        m.visitTypeInsn(CHECKCAST, MODIFIER);
        m.visitVarInsn(ASTORE, 5);
        // states[i++] = new RuleState(rule.name, rule.desc, ..., rule.oldAccess, rule.newAccess);
        m.visitVarInsn(ALOAD, 2);
        m.visitVarInsn(ILOAD, 4);
        m.visitTypeInsn(NEW, StockTransformMemo.RULE);
        m.visitInsn(DUP);
        for (String name : new String[] {"name", "desc"}) {
            readField(m, name, "Ljava/lang/String;");
        }
        readField(m, "targetAccess", "I");
        for (String name : new String[] {"changeFinal", "markFinal", "modifyClassVisibility"}) {
            readField(m, name, "Z");
        }
        readField(m, "oldAccess", "I");
        readField(m, "newAccess", "I");
        m.visitMethodInsn(
                INVOKESPECIAL,
                StockTransformMemo.RULE,
                "<init>",
                "(Ljava/lang/String;Ljava/lang/String;IZZZII)V",
                false);
        m.visitInsn(AASTORE);
        m.visitIincInsn(4, 1);
        m.visitJumpInsn(GOTO, loop);
        m.visitLabel(end);
        m.visitVarInsn(ALOAD, 2);
        m.visitInsn(ARETURN);
        return m;
    }

    private static void readField(MethodNode m, String name, String desc) {
        m.visitVarInsn(ALOAD, 5);
        m.visitFieldInsn(GETFIELD, MODIFIER, name, desc);
    }

    /** A cache hit must produce the diagnostic rule state that the stock transformer would write. */
    private static MethodNode restoreRuleStates() {
        var m = new MethodNode(
                ACC_PRIVATE | ACC_SYNTHETIC,
                RESTORE_METHOD,
                "(Ljava/lang/String;" + StockTransformMemo.RULES + ")V",
                null,
                null);
        Label loop = new Label();
        Label end = new Label();
        m.visitVarInsn(ALOAD, 0);
        m.visitFieldInsn(GETFIELD, TARGET, "modifiers", "Lcom/google/common/collect/Multimap;");
        m.visitVarInsn(ALOAD, 1);
        m.visitMethodInsn(
                INVOKEINTERFACE,
                "com/google/common/collect/Multimap",
                "get",
                "(Ljava/lang/Object;)Ljava/util/Collection;",
                true);
        m.visitMethodInsn(INVOKEINTERFACE, "java/util/Collection", "iterator", "()Ljava/util/Iterator;", true);
        m.visitVarInsn(ASTORE, 3);
        m.visitInsn(ICONST_0);
        m.visitVarInsn(ISTORE, 4);
        m.visitLabel(loop);
        m.visitVarInsn(ALOAD, 3);
        m.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true);
        m.visitJumpInsn(IFEQ, end);
        m.visitVarInsn(ALOAD, 3);
        m.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true);
        m.visitTypeInsn(CHECKCAST, MODIFIER);
        m.visitVarInsn(ASTORE, 5);
        for (String field : new String[] {"oldAccess", "newAccess"}) {
            m.visitVarInsn(ALOAD, 5);
            m.visitVarInsn(ALOAD, 2);
            m.visitVarInsn(ILOAD, 4);
            m.visitInsn(AALOAD);
            m.visitMethodInsn(INVOKEVIRTUAL, StockTransformMemo.RULE, field, "()I", false);
            m.visitFieldInsn(PUTFIELD, MODIFIER, field, "I");
        }
        m.visitIincInsn(4, 1);
        m.visitJumpInsn(GOTO, loop);
        m.visitLabel(end);
        m.visitInsn(RETURN);
        return m;
    }
}
