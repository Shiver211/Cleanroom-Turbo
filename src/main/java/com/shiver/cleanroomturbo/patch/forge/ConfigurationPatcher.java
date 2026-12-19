package com.shiver.cleanroomturbo.patch.forge;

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
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Patches Forge {@code net.minecraftforge.common.config.Configuration#save()} to buffer output in
 * memory via {@link com.shiver.cleanroomturbo.runtime.forge.ConfigurationRuntimeHelper} and skip
 * redundant disk writes when the config file is unchanged.
 */
public final class ConfigurationPatcher implements ClassPatcher, Opcodes {

    public static final String TARGET = "net/minecraftforge/common/config/Configuration";
    private static final String HELPER = "com/shiver/cleanroomturbo/runtime/forge/ConfigurationRuntimeHelper";

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isConfigSaveEnabled();
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] basicClass) {
        ClassNode cn = ClassPatcher.readTree(basicClass);
        for (MethodNode mn : cn.methods) {
            if ("save".equals(mn.name) && "()V".equals(mn.desc)) {
                if (patchSave(mn)) {
                    TurboConfig.debugLog("Patched " + TARGET);
                    return ClassPatcher.writeFrames(loader, cn);
                }
                TurboConfig.warn("Configuration.save() bytecode pattern mismatch; skipping Configuration patch");
                return null;
            }
        }
        return null;
    }

    private static boolean patchSave(MethodNode mn) {
        // Locate:
        //   1) First `GETFIELD Configuration.file` (start of mkdirs/exists/canWrite block, right after PARENT check)
        //   2) `NEW java/io/FileOutputStream ... INVOKESPECIAL <init>(Ljava/io/File;)V; ASTORE fosVar`
        //   3) `INVOKEVIRTUAL java/io/FileOutputStream.close()V`
        AbstractInsnNode firstFileGet = null;
        MethodInsnNode fosInit = null;
        VarInsnNode fosStore = null;
        MethodInsnNode fosClose = null;

        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (firstFileGet == null
                    && insn instanceof FieldInsnNode fin
                    && fin.getOpcode() == GETFIELD
                    && TARGET.equals(fin.owner)
                    && "file".equals(fin.name)
                    && "Ljava/io/File;".equals(fin.desc)) {
                AbstractInsnNode prev = insn.getPrevious();
                if (prev instanceof VarInsnNode vin && vin.getOpcode() == ALOAD && vin.var == 0) {
                    firstFileGet = prev;
                }
            } else if (fosInit == null
                    && insn instanceof MethodInsnNode min
                    && min.getOpcode() == INVOKESPECIAL
                    && "java/io/FileOutputStream".equals(min.owner)
                    && "<init>".equals(min.name)
                    && "(Ljava/io/File;)V".equals(min.desc)) {
                AbstractInsnNode next = insn.getNext();
                if (next instanceof VarInsnNode vin && vin.getOpcode() == ASTORE) {
                    fosInit = min;
                    fosStore = vin;
                }
            } else if (fosInit != null
                    && fosClose == null
                    && insn instanceof MethodInsnNode min
                    && min.getOpcode() == INVOKEVIRTUAL
                    && "java/io/FileOutputStream".equals(min.owner)
                    && "close".equals(min.name)
                    && "()V".equals(min.desc)) {
                fosClose = min;
            }
        }

        if (firstFileGet == null || fosInit == null || fosStore == null || fosClose == null) {
            return false;
        }

        // Verify NEW java/io/FileOutputStream appears before fosInit
        boolean foundNewFos = false;
        for (AbstractInsnNode p = fosInit.getPrevious(); p != null && p != firstFileGet; p = p.getPrevious()) {
            if (p instanceof TypeInsnNode tin
                    && tin.getOpcode() == NEW
                    && "java/io/FileOutputStream".equals(tin.desc)) {
                foundNewFos = true;
                break;
            }
        }
        if (!foundNewFos) {
            return false;
        }

        // Replace everything from firstFileGet..fosStore (inclusive) with:
        //   OutputStream fos = ConfigurationRuntimeHelper.openSaveStream(this.file);
        //   if (fos == null) return;
        // Keep labels inside the removed range? No jumps from outside target labels inside 20..83 except try-catch
        // start labels; preserve any LabelNode encountered so try-catch boundaries stay valid.
        int fosVar = fosStore.var;
        InsnList replacement = new InsnList();
        replacement.add(new VarInsnNode(ALOAD, 0));
        replacement.add(new FieldInsnNode(GETFIELD, TARGET, "file", "Ljava/io/File;"));
        replacement.add(new MethodInsnNode(
                INVOKESTATIC, HELPER, "openSaveStream", "(Ljava/io/File;)Ljava/io/OutputStream;", false));
        replacement.add(new InsnNode(DUP));
        LabelNode nonNull = new LabelNode();
        replacement.add(new JumpInsnNode(IFNONNULL, nonNull));
        replacement.add(new InsnNode(POP));
        replacement.add(new InsnNode(RETURN));
        replacement.add(nonNull);
        replacement.add(new VarInsnNode(ASTORE, fosVar));

        // Remove non-label instructions in [firstFileGet .. fosStore] and insert replacement right after fosStore
        AbstractInsnNode cursor = firstFileGet;
        AbstractInsnNode stopAfter = fosStore.getNext();
        while (cursor != null && cursor != stopAfter) {
            AbstractInsnNode next = cursor.getNext();
            if (!(cursor instanceof LabelNode)) {
                mn.instructions.remove(cursor);
            }
            cursor = next;
        }
        if (stopAfter != null) {
            mn.instructions.insertBefore(stopAfter, replacement);
        } else {
            mn.instructions.add(replacement);
        }

        // Prune any try-catch block whose protected range became empty (e.g. the removed mkdirs/createNewFile block)
        if (mn.tryCatchBlocks != null && !mn.tryCatchBlocks.isEmpty()) {
            mn.tryCatchBlocks.removeIf(ConfigurationPatcher::isTryCatchRangeEmpty);
        }

        // Update FileOutputStream.close() -> OutputStream.close()
        fosClose.owner = "java/io/OutputStream";
        mn.localVariables = null;
        return true;
    }

    private static boolean isTryCatchRangeEmpty(TryCatchBlockNode tcb) {
        if (tcb.start == null || tcb.end == null || tcb.start == tcb.end) {
            return true;
        }
        for (AbstractInsnNode insn = tcb.start.getNext(); insn != null && insn != tcb.end; insn = insn.getNext()) {
            if (insn.getOpcode() >= 0) {
                return false;
            }
        }
        return true;
    }
}
