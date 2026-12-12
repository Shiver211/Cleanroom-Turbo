package com.shiver.cleanroomturbo.patch.mixin;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;

import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Patches {@code org.spongepowered.asm.mixin.CleanroomUtil} so {@code findCompatibilityResource}
 * and compatibility lookup cache by {@code IMixinConfigSource}, eliminating per-check
 * {@code Files.isDirectory} syscalls.
 */
public final class CleanroomUtilPatcher implements ClassPatcher, Opcodes {

    public static final String TARGET = "org/spongepowered/asm/mixin/CleanroomUtil";
    private static final String CACHE_CLASS = "com/shiver/cleanroomturbo/runtime/mixin/CleanroomUtilCache";
    private static final String SOURCE_DESC = "Lorg/spongepowered/asm/mixin/extensibility/IMixinConfigSource;";
    private static final String INFO_DESC = "Lorg/spongepowered/asm/mixin/extensibility/IMixinInfo;";

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isCleanmixEnabled();
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] basicClass) {
        ClassNode cn = ClassPatcher.readTree(basicClass);
        boolean patchedFind = false;
        boolean patchedGet = false;

        for (MethodNode mn : cn.methods) {
            if ("findCompatibilityResource".equals(mn.name) && ("(" + SOURCE_DESC + ")Ljava/net/URL;").equals(mn.desc)) {
                patchedFind = patchFindCompatibilityResource(mn);
            } else if ("getCompatibilities".equals(mn.name) && ("(" + INFO_DESC + ")Ljava/util/Map;").equals(mn.desc)) {
                patchedGet = patchGetCompatibilities(mn);
            }
        }

        if (!patchedFind && !patchedGet) {
            TurboConfig.warn("CleanroomUtil signature mismatch; skipping CleanroomUtil patch");
            return null;
        }
        TurboConfig.debugLog("Patched " + TARGET + " (find=" + patchedFind + ", get=" + patchedGet + ")");
        return ClassPatcher.writeFrames(loader, cn);
    }

    private static boolean patchFindCompatibilityResource(MethodNode mn) {
        // Insert early cache check on slot 0 (IMixinConfigSource source)
        InsnList prefix = new InsnList();
        LabelNode missLabel = new LabelNode();
        prefix.add(new VarInsnNode(ALOAD, 0));
        prefix.add(new MethodInsnNode(INVOKESTATIC, CACHE_CLASS, "getCachedUrlLookup",
                "(Ljava/lang/Object;)Ljava/lang/Object;", false));
        prefix.add(new InsnNode(DUP));
        prefix.add(new JumpInsnNode(IFNULL, missLabel));
        prefix.add(new InsnNode(DUP));
        prefix.add(new MethodInsnNode(INVOKESTATIC, CACHE_CLASS, "isNullSentinel", "(Ljava/lang/Object;)Z", false));
        LabelNode notSentinel = new LabelNode();
        prefix.add(new JumpInsnNode(IFEQ, notSentinel));
        prefix.add(new InsnNode(POP));
        prefix.add(new InsnNode(ACONST_NULL));
        prefix.add(new InsnNode(ARETURN));
        prefix.add(notSentinel);
        prefix.add(new TypeInsnNode(CHECKCAST, "java/net/URL"));
        prefix.add(new InsnNode(ARETURN));
        prefix.add(missLabel);
        prefix.add(new InsnNode(POP));

        // Wrap every ARETURN (cache before returning)
        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == ARETURN) {
                InsnList store = new InsnList();
                store.add(new InsnNode(DUP));
                store.add(new VarInsnNode(ALOAD, 0));
                store.add(new InsnNode(SWAP));
                store.add(new MethodInsnNode(INVOKESTATIC, CACHE_CLASS, "putUrlLookup",
                        "(Ljava/lang/Object;Ljava/net/URL;)V", false));
                mn.instructions.insertBefore(insn, store);
            }
        }
        mn.instructions.insert(prefix);
        return true;
    }

    private static boolean patchGetCompatibilities(MethodNode mn) {
        // At entry: source = mixin.getConfig().getSource();
        // Check CleanroomUtilCache.getCachedCompatBySource(source) first.
        // Note: Only safe to cache by `source` if findCompatibilityResource(source) returned non-null,
        // otherwise getCompatibilities depends on mixin.getClassName().
        // Since findCompatibilityResource(source) is already cached cleanly, here we cache AFTER
        // findCompatibilityResource(source) succeeds!
        // Specifically: after slot 1 `metadataResource` is populated by `findCompatibilityResource(source)`,
        // wait: simple & rock-solid is to cache ONLY if `source != null && cachedUrl != NULL_SENTINEL`!
        InsnList prefix = new InsnList();
        LabelNode miss = new LabelNode();

        prefix.add(new VarInsnNode(ALOAD, 0));
        prefix.add(new MethodInsnNode(INVOKEINTERFACE, "org/spongepowered/asm/mixin/extensibility/IMixinInfo",
                "getConfig", "()Lorg/spongepowered/asm/mixin/extensibility/IMixinConfig;", true));
        prefix.add(new MethodInsnNode(INVOKEINTERFACE, "org/spongepowered/asm/mixin/extensibility/IMixinConfig",
                "getSource", "()" + SOURCE_DESC, true));
        prefix.add(new InsnNode(DUP));
        prefix.add(new MethodInsnNode(INVOKESTATIC, CACHE_CLASS, "getCachedCompatBySource",
                "(Ljava/lang/Object;)Ljava/util/Map;", false));
        prefix.add(new InsnNode(DUP));
        LabelNode noCompat = new LabelNode();
        prefix.add(new JumpInsnNode(IFNULL, noCompat));
        prefix.add(new InsnNode(SWAP));
        prefix.add(new InsnNode(POP));
        prefix.add(new InsnNode(ARETURN));
        prefix.add(noCompat);
        prefix.add(new InsnNode(POP2)); // pop source copy + null map
        prefix.add(miss);

        // Before every ARETURN: if source != null && findCompatibilityResource(source) != null -> cache map by source
        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == ARETURN) {
                InsnList store = new InsnList();
                LabelNode skipStore = new LabelNode();
                store.add(new InsnNode(DUP)); // retMap, retMap
                store.add(new VarInsnNode(ALOAD, 0));
                store.add(new MethodInsnNode(INVOKEINTERFACE, "org/spongepowered/asm/mixin/extensibility/IMixinInfo",
                        "getConfig", "()Lorg/spongepowered/asm/mixin/extensibility/IMixinConfig;", true));
                store.add(new MethodInsnNode(INVOKEINTERFACE, "org/spongepowered/asm/mixin/extensibility/IMixinConfig",
                        "getSource", "()" + SOURCE_DESC, true));
                store.add(new InsnNode(DUP)); // retMap, retMap, source, source
                store.add(new MethodInsnNode(INVOKESTATIC, CACHE_CLASS, "getCachedUrlLookup",
                        "(Ljava/lang/Object;)Ljava/lang/Object;", false));
                store.add(new InsnNode(DUP));
                LabelNode urlNotFound = new LabelNode();
                store.add(new JumpInsnNode(IFNULL, urlNotFound));
                store.add(new MethodInsnNode(INVOKESTATIC, CACHE_CLASS, "isNullSentinel",
                        "(Ljava/lang/Object;)Z", false));
                store.add(new JumpInsnNode(IFNE, skipStore)); // sentinel -> skip source cache
                // stack: [retMap, retMap, source]
                store.add(new InsnNode(SWAP)); // [retMap, source, retMap]
                store.add(new MethodInsnNode(INVOKESTATIC, CACHE_CLASS, "putCompatBySource",
                        "(Ljava/lang/Object;Ljava/util/Map;)V", false));
                LabelNode doneStore = new LabelNode();
                store.add(new JumpInsnNode(GOTO, doneStore));

                store.add(urlNotFound);
                store.add(new InsnNode(POP)); // pop null lookup
                store.add(skipStore);
                store.add(new InsnNode(POP2)); // pop source + extra retMap copy
                store.add(doneStore);
                mn.instructions.insertBefore(insn, store);
            }
        }
        mn.instructions.insert(prefix);
        return true;
    }
}
