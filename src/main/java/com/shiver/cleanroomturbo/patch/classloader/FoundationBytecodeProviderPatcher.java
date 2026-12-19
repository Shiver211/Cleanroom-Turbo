package com.shiver.cleanroomturbo.patch.classloader;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import com.shiver.cleanroomturbo.patch.transform.DeobfuscationPatcher;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Patches CleanMix {@code FoundationBytecodeProvider.applyTransformers} to:
 * <ul>
 *   <li>Route delegated legacy transformers through {@code TransformChainCache.runDelegatedLegacy}
 *       so Mixin {@code ClassInfo} / {@code MixinInfo} bytecode probes hit {@code CompleteTransformCache}</li>
 *   <li>Scope nested Mixin inspections with {@code DeobfRuntimeHelper.enterTransform/exitTransform}</li>
 * </ul>
 */
public final class FoundationBytecodeProviderPatcher implements ClassPatcher, Opcodes {
    public static final String TARGET = "com/cleanroommc/cleanmix/service/FoundationBytecodeProvider";
    private static final String PROVIDER_DESC = "Lcom/cleanroommc/cleanmix/service/FoundationTransformerProvider;";
    private static final String LOCK_DESC = "Lorg/spongepowered/asm/util/ReEntranceLock;";
    private static final String TRACKER_DESC = "Lcom/cleanroommc/cleanmix/service/FoundationClassTracker;";

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isCleanmixEnabled()
                && (TurboConfig.isDeobfEnabled() || TurboConfig.isTransformDiskCacheEnabled());
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] basicClass) {
        ClassNode cn = ClassPatcher.readTree(basicClass);
        boolean hasProvider = false;
        boolean hasLock = false;
        boolean hasTracker = false;
        for (FieldNode fn : cn.fields) {
            if ("transformerProvider".equals(fn.name) && PROVIDER_DESC.equals(fn.desc)) {
                hasProvider = true;
            } else if ("lock".equals(fn.name) && LOCK_DESC.equals(fn.desc)) {
                hasLock = true;
            } else if ("classTracker".equals(fn.name) && TRACKER_DESC.equals(fn.desc)) {
                hasTracker = true;
            }
        }
        boolean modified = false;
        for (MethodNode method : cn.methods) {
            if ("applyTransformers".equals(method.name)
                    && "(Ljava/lang/String;Ljava/lang/String;[B)[B".equals(method.desc)) {
                if (TurboConfig.isTransformDiskCacheEnabled() && hasProvider && hasLock && hasTracker) {
                    rewriteApplyTransformers(method);
                    modified = true;
                }
                if (TurboConfig.isDeobfEnabled()) {
                    modified |= DeobfuscationPatcher.scopeRawTransform(method);
                }
            }
        }
        if (!modified) {
            return null;
        }
        TurboConfig.debugLog("Patched " + TARGET);
        return ClassPatcher.writeFrames(loader, cn);
    }

    private static void rewriteApplyTransformers(MethodNode mn) {
        mn.instructions.clear();
        mn.tryCatchBlocks.clear();
        mn.localVariables = null;

        MethodVisitor mv = mn;
        mv.visitCode();

        // if (basicClass == null) return null;
        mv.visitVarInsn(ALOAD, 3);
        Label nonNull = new Label();
        mv.visitJumpInsn(IFNONNULL, nonNull);
        mv.visitInsn(ACONST_NULL);
        mv.visitInsn(ARETURN);

        // if (this.classTracker.isClassExcluded(name, transformedName)) return basicClass;
        mv.visitLabel(nonNull);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "classTracker", TRACKER_DESC);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitVarInsn(ALOAD, 2);
        mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "com/cleanroommc/cleanmix/service/FoundationClassTracker",
                "isClassExcluded",
                "(Ljava/lang/String;Ljava/lang/String;)Z",
                false);
        Label notExcluded = new Label();
        mv.visitJumpInsn(IFEQ, notExcluded);
        mv.visitVarInsn(ALOAD, 3);
        mv.visitInsn(ARETURN);

        // return TransformChainCache.runDelegatedLegacy(
        //     this.transformerProvider.getDelegatedLegacyTransformers(),
        //     this.lock, this.transformerProvider, name, transformedName, basicClass);
        mv.visitLabel(notExcluded);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "transformerProvider", PROVIDER_DESC);
        mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "com/cleanroommc/cleanmix/service/FoundationTransformerProvider",
                "getDelegatedLegacyTransformers",
                "()Ljava/util/List;",
                false);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "lock", LOCK_DESC);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "transformerProvider", PROVIDER_DESC);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitVarInsn(ALOAD, 2);
        mv.visitVarInsn(ALOAD, 3);
        mv.visitMethodInsn(
                INVOKESTATIC,
                "com/shiver/cleanroomturbo/runtime/transform/TransformChainCache",
                "runDelegatedLegacy",
                "(Ljava/util/List;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B)[B",
                false);
        mv.visitInsn(ARETURN);

        mv.visitMaxs(6, 4);
        mv.visitEnd();
    }
}
