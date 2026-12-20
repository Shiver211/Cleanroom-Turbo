package com.shiver.cleanroomturbo.patch.forge;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Patches {@code net.minecraftforge.fml.common.discovery.ASMDataTable} so
 * {@code containerAnnotationData} is {@code volatile} and {@code getAnnotationsFor(ModContainer)}
 * caches the field into a local variable instead of reading it twice. This makes post-startup
 * clearing of {@code containerAnnotationData} lock-free and immune to NPE races (as well as
 * deadlock-free if StellarCore's {@code MixinASMDataTable} is also active).
 */
public final class AsmDataTablePatcher implements ClassPatcher, Opcodes {

    public static final String TARGET = "net/minecraftforge/fml/common/discovery/ASMDataTable";
    private static final String FIELD_NAME = "containerAnnotationData";
    private static final String FIELD_DESC = "Ljava/util/Map;";
    private static final String METHOD_DESC =
            "(Lnet/minecraftforge/fml/common/ModContainer;)Lcom/google/common/collect/SetMultimap;";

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

        FieldNode containerField = null;
        for (FieldNode fn : cn.fields) {
            if ("stellar_core$atomicRef".equals(fn.name)) {
                TurboConfig.debugLog("Skipping " + TARGET + " patch: StellarCore AtomicReference mixin already active");
                return null;
            }
            if (FIELD_NAME.equals(fn.name) && FIELD_DESC.equals(fn.desc)) {
                containerField = fn;
            }
        }
        if (containerField == null) {
            TurboConfig.warn("ASMDataTable.containerAnnotationData field not found; skipping ASMDataTable patch");
            return null;
        }

        MethodNode targetMethod = null;
        for (MethodNode mn : cn.methods) {
            if ("getAnnotationsFor".equals(mn.name) && METHOD_DESC.equals(mn.desc)) {
                targetMethod = mn;
                break;
            }
        }
        if (targetMethod == null || !patchGetAnnotationsFor(targetMethod)) {
            TurboConfig.warn("ASMDataTable.getAnnotationsFor signature mismatch; skipping ASMDataTable patch");
            return null;
        }

        containerField.access |= ACC_VOLATILE;
        TurboConfig.debugLog("Patched " + TARGET);
        return ClassPatcher.writeFrames(loader, cn);
    }

    private static boolean patchGetAnnotationsFor(MethodNode mn) {
        FieldInsnNode firstGet = null;
        FieldInsnNode put = null;
        FieldInsnNode secondGet = null;

        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof FieldInsnNode fin
                    && TARGET.equals(fin.owner)
                    && FIELD_NAME.equals(fin.name)
                    && FIELD_DESC.equals(fin.desc)) {
                if (fin.getOpcode() == GETFIELD) {
                    if (firstGet == null) {
                        firstGet = fin;
                    } else if (secondGet == null) {
                        secondGet = fin;
                    } else {
                        return false;
                    }
                } else if (fin.getOpcode() == PUTFIELD) {
                    if (put == null) {
                        put = fin;
                    } else {
                        return false;
                    }
                }
            }
        }

        if (firstGet == null || put == null || secondGet == null) {
            return false;
        }
        AbstractInsnNode afterFirst = nextRealInsn(firstGet);
        if (!(afterFirst instanceof JumpInsnNode jump) || jump.getOpcode() != IFNONNULL) {
            return false;
        }
        AbstractInsnNode beforeSecond = prevRealInsn(secondGet);
        if (!(beforeSecond instanceof VarInsnNode loadThis)
                || loadThis.getOpcode() != ALOAD
                || loadThis.var != 0) {
            return false;
        }

        int cachedVar = ClassPatcher.nextLocalSlot(mn);
        mn.maxLocals = cachedVar + 1;

        // 1) After first GETFIELD: DUP; ASTORE cachedVar  (stack still has Map for IFNONNULL)
        InsnList saveFirst = new InsnList();
        saveFirst.add(new InsnNode(DUP));
        saveFirst.add(new VarInsnNode(ASTORE, cachedVar));
        mn.instructions.insert(firstGet, saveFirst);

        // 2) Before PUTFIELD: DUP; ASTORE cachedVar  (stack still has [this, Map] for PUTFIELD)
        InsnList saveBuilt = new InsnList();
        saveBuilt.add(new InsnNode(DUP));
        saveBuilt.add(new VarInsnNode(ASTORE, cachedVar));
        mn.instructions.insertBefore(put, saveBuilt);

        // 3) Replace `ALOAD 0; GETFIELD containerAnnotationData` with `ALOAD cachedVar`
        mn.instructions.insertBefore(loadThis, new VarInsnNode(ALOAD, cachedVar));
        mn.instructions.remove(loadThis);
        mn.instructions.remove(secondGet);
        return true;
    }

    private static AbstractInsnNode nextRealInsn(AbstractInsnNode insn) {
        for (AbstractInsnNode cur = insn.getNext(); cur != null; cur = cur.getNext()) {
            if (cur.getOpcode() >= 0) {
                return cur;
            }
        }
        return null;
    }

    private static AbstractInsnNode prevRealInsn(AbstractInsnNode insn) {
        for (AbstractInsnNode cur = insn.getPrevious(); cur != null; cur = cur.getPrevious()) {
            if (cur.getOpcode() >= 0) {
                return cur;
            }
        }
        return null;
    }
}
