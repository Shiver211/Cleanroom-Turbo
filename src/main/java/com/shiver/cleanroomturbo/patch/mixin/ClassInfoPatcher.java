package com.shiver.cleanroomturbo.patch.mixin;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Patches {@code org.spongepowered.asm.mixin.transformer.ClassInfo} so its static {@code cache}
 * map is wrapped in {@link java.util.Collections#synchronizedMap(java.util.Map)} (preserving
 * {@code null}-value negative cache entries) and {@code invalidateReferences} synchronizes on
 * {@code cache}, allowing safe post-startup eviction of unneeded {@code ClassInfo} entries.
 */
public final class ClassInfoPatcher implements ClassPatcher, Opcodes {

    public static final String TARGET = "org/spongepowered/asm/mixin/transformer/ClassInfo";
    private static final String CACHE_DESC = "Ljava/util/Map;";

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isCleanmixMemoryEnabled();
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] basicClass) {
        ClassNode cn = ClassPatcher.readTree(basicClass);

        boolean patchedClinit = false;
        boolean patchedInvalidate = false;
        boolean hasInvalidate = false;

        for (MethodNode mn : cn.methods) {
            if ("<clinit>".equals(mn.name) && "()V".equals(mn.desc)) {
                patchedClinit = patchClinit(mn);
            } else if ("invalidateReferences".equals(mn.name)
                    && ("(L" + TARGET + ";Ljava/lang/String;)V").equals(mn.desc)) {
                hasInvalidate = true;
                patchedInvalidate = synchronizeOnCache(mn);
            }
        }

        if (!patchedClinit || (hasInvalidate && !patchedInvalidate)) {
            TurboConfig.warn("ClassInfo signature mismatch (clinit=" + patchedClinit
                    + ", invalidate=" + patchedInvalidate + "); skipping ClassInfo patch");
            return null;
        }
        TurboConfig.debugLog("Patched " + TARGET);
        return ClassPatcher.writeFrames(loader, cn);
    }

    private static boolean patchClinit(MethodNode mn) {
        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof FieldInsnNode fin
                    && fin.getOpcode() == PUTSTATIC
                    && TARGET.equals(fin.owner)
                    && "cache".equals(fin.name)
                    && CACHE_DESC.equals(fin.desc)) {
                MethodInsnNode wrap = new MethodInsnNode(
                        INVOKESTATIC,
                        "java/util/Collections",
                        "synchronizedMap",
                        "(Ljava/util/Map;)Ljava/util/Map;",
                        false);
                mn.instructions.insertBefore(fin, wrap);
                return true;
            }
        }
        return false;
    }

    private static boolean synchronizeOnCache(MethodNode mn) {
        if (mn.instructions.size() == 0) {
            return false;
        }
        int lockVar = ClassPatcher.nextLocalSlot(mn);
        int exVar = lockVar + 1;
        mn.maxLocals = exVar + 1;

        LabelNode tryStart = new LabelNode();
        LabelNode tryEnd = new LabelNode();
        LabelNode normalExit = new LabelNode();
        LabelNode catchHandler = new LabelNode();

        InsnList enter = new InsnList();
        enter.add(new FieldInsnNode(GETSTATIC, TARGET, "cache", CACHE_DESC));
        enter.add(new InsnNode(DUP));
        enter.add(new VarInsnNode(ASTORE, lockVar));
        enter.add(new InsnNode(MONITORENTER));
        enter.add(tryStart);
        mn.instructions.insert(enter);

        // Route all normal RETURN paths to a single exit block outside [tryStart, tryEnd)
        // so normal MONITOREXIT is never covered by the catch-all handler (standard javac layout).
        boolean foundReturn = false;
        for (AbstractInsnNode insn : mn.instructions.toArray()) {
            if (insn.getOpcode() == RETURN) {
                foundReturn = true;
                mn.instructions.insertBefore(insn, new JumpInsnNode(GOTO, normalExit));
                mn.instructions.remove(insn);
            }
        }
        if (!foundReturn) {
            return false;
        }

        InsnList tail = new InsnList();
        tail.add(tryEnd);
        tail.add(normalExit);
        tail.add(new VarInsnNode(ALOAD, lockVar));
        tail.add(new InsnNode(MONITOREXIT));
        tail.add(new InsnNode(RETURN));
        tail.add(catchHandler);
        tail.add(new VarInsnNode(ASTORE, exVar));
        tail.add(new VarInsnNode(ALOAD, lockVar));
        tail.add(new InsnNode(MONITOREXIT));
        tail.add(new VarInsnNode(ALOAD, exVar));
        tail.add(new InsnNode(ATHROW));
        mn.instructions.add(tail);

        mn.tryCatchBlocks.add(new TryCatchBlockNode(tryStart, tryEnd, catchHandler, null));
        return true;
    }
}
