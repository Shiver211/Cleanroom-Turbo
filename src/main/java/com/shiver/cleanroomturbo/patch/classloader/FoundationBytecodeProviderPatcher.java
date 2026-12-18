package com.shiver.cleanroomturbo.patch.classloader;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import com.shiver.cleanroomturbo.patch.transform.DeobfuscationPatcher;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Patches CleanMix {@code FoundationBytecodeProvider.applyTransformers} to scope nested Mixin inspections
 * with {@code DeobfRuntimeHelper.enterTransform/exitTransform}.
 */
public final class FoundationBytecodeProviderPatcher implements ClassPatcher, Opcodes {
    public static final String TARGET = "com/cleanroommc/cleanmix/service/FoundationBytecodeProvider";

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isCleanmixEnabled() && TurboConfig.isDeobfEnabled();
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] basicClass) {
        ClassNode cn = ClassPatcher.readTree(basicClass);
        for (MethodNode method : cn.methods) {
            if ("applyTransformers".equals(method.name)
                    && "(Ljava/lang/String;Ljava/lang/String;[B)[B".equals(method.desc)) {
                if (DeobfuscationPatcher.scopeRawTransform(method)) {
                    return ClassPatcher.writeFrames(loader, cn);
                }
            }
        }
        return null;
    }
}
