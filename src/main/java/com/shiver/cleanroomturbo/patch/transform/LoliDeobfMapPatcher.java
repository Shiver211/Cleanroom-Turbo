package com.shiver.cleanroomturbo.patch.transform;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Prevents LoliASM's {@code DeobfuscatedMappingsMap.of(Map, boolean)} from overwriting
 * Cleanroom-Turbo's thread-safe O(1) {@code ConcurrentHashMap}/{@code ImmutableMap} deobf tables
 * with a non-thread-safe {@code Object2ObjectOpenHashMap} of O(N) {@code Object2ObjectArrayMap}s
 * (and desynchronizing {@code DeobfRuntimeHelper}'s map references).
 */
public final class LoliDeobfMapPatcher implements ClassPatcher, Opcodes {
    public static final String TARGET = "zone/rong/loliasm/api/datastructures/deobf/DeobfuscatedMappingsMap";

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isDeobfEnabled();
    }

    @Override
    public boolean isOptional() {
        return true;
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] basicClass) {
        ClassNode cn = ClassPatcher.readTree(basicClass);
        for (MethodNode mn : cn.methods) {
            if ("of".equals(mn.name)
                    && "(Ljava/util/Map;Z)Ljava/util/Map;".equals(mn.desc)
                    && (mn.access & ACC_STATIC) != 0) {
                mn.instructions.clear();
                mn.tryCatchBlocks.clear();
                mn.localVariables = null;
                mn.instructions.add(new VarInsnNode(ALOAD, 0));
                mn.instructions.add(new InsnNode(ARETURN));
                TurboConfig.debugLog("Patched " + TARGET + ".of to preserve O(1) concurrent deobf maps");
                return ClassPatcher.writeMaxs(cn);
            }
        }
        return null;
    }
}
