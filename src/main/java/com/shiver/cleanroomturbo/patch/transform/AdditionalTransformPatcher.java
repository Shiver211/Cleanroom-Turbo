package com.shiver.cleanroomturbo.patch.transform;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * Adds persistent rule-aware memoization to fingerprinted Forge {@code FieldRedirectTransformer}
 * and {@code MarkerTransformer} implementations via {@link StockTransformMemo}.
 */
public final class AdditionalTransformPatcher implements ClassPatcher, Opcodes {
    public static final String FIELD = "net/minecraftforge/fml/common/asm/transformers/FieldRedirectTransformer";
    public static final String MARKER = "net/minecraftforge/fml/common/asm/transformers/MarkerTransformer";
    private static final String CACHE = "com/shiver/cleanroomturbo/runtime/transform/TransformSnapshotCache";
    private static final String RULE_METHOD = "ct$pureRuleStates";
    private final String target;
    private final String fingerprint;

    public AdditionalTransformPatcher(String target) {
        this.target = target;
        fingerprint = target.equals(FIELD)
                ? "870b5d635fda6b9ed3b9187fa50f3f3e40aa2e865a9b3e58fd60a48b46cbeda0"
                : "4e6cfcb07fc52cb7ad5e79c49a5e2f53b18afba64b8be1eec67b23a6f779a163";
    }

    @Override
    public String targetInternalName() {
        return target;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isTransformCacheEnabled();
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] input) {
        if (!fingerprint.equals(Sha256.of(input))) {
            return null;
        }
        ClassNode owner = ClassPatcher.readTree(input);
        for (MethodNode method : owner.methods) {
            if (!method.name.equals("transform") || !method.desc.equals("(Ljava/lang/String;Ljava/lang/String;[B)[B")) {
                continue;
            }
            for (var instruction : method.instructions) {
                if (instruction instanceof TypeInsnNode type
                        && type.getOpcode() == NEW
                        && type.desc.endsWith("/ClassNode")) {
                    if (!StockTransformMemo.add(
                            owner,
                            method,
                            instruction,
                            "ct$pureMemo",
                            RULE_METHOD,
                            null,
                            fingerprint,
                            target.equals(MARKER) ? 1 : 2)) {
                        return null;
                    }
                    owner.methods.add(rules());
                    return ClassPatcher.writeFrames(loader, owner);
                }
            }
        }
        return null;
    }

    private MethodNode rules() {
        var method = new MethodNode(
                ACC_PRIVATE | ACC_SYNTHETIC,
                RULE_METHOD,
                "(Ljava/lang/String;)" + StockTransformMemo.RULES,
                null,
                null);
        if (target.equals(MARKER)) {
            method.visitVarInsn(ALOAD, 0);
            method.visitFieldInsn(GETFIELD, MARKER, "markers", "Lcom/google/common/collect/ListMultimap;");
            method.visitVarInsn(ALOAD, 1);
            method.visitMethodInsn(
                    INVOKEINTERFACE,
                    "com/google/common/collect/ListMultimap",
                    "get",
                    "(Ljava/lang/Object;)Ljava/util/List;",
                    true);
            method.visitMethodInsn(
                    INVOKESTATIC, CACHE, "stringRules", "(Ljava/util/Collection;)" + StockTransformMemo.RULES, false);
        } else {
            String[] fields = {"clsName", "TYPE", "DESC", "bypass"};
            method.visitInsn(ICONST_4);
            method.visitTypeInsn(ANEWARRAY, "java/lang/String");
            for (int i = 0; i < fields.length; i++) {
                method.visitInsn(DUP);
                method.visitInsn(ICONST_0 + i);
                method.visitVarInsn(ALOAD, 0);
                method.visitFieldInsn(GETFIELD, FIELD, fields[i], "Ljava/lang/String;");
                method.visitInsn(AASTORE);
            }
            method.visitMethodInsn(
                    INVOKESTATIC, CACHE, "stringRules", "([Ljava/lang/String;)" + StockTransformMemo.RULES, false);
        }
        method.visitInsn(ARETURN);
        return method;
    }
}
