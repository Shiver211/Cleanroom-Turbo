package com.shiver.cleanroomturbo.patch.mixin;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Patches {@code org.spongepowered.asm.mixin.refmap.ReferenceMapper} so repeated calls to
 * {@code read(String)} reuse compacted, order-preserving, immutable, null-safe, serializable
 * mapping tables scoped by classloader, while preserving an independent shell instance (and
 * {@code context}) per {@code MixinConfig}.
 */
public final class ReferenceMapperPatcher implements ClassPatcher, Opcodes {

    public static final String TARGET = "org/spongepowered/asm/mixin/refmap/ReferenceMapper";
    private static final String TARGET_DESC = "L" + TARGET + ";";
    private static final String CACHE_CLASS = "com/shiver/cleanroomturbo/runtime/mixin/RefmapCache";
    private static final String MAP_DESC = "Ljava/util/Map;";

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

        FieldNode mappingsField = null;
        FieldNode dataField = null;
        boolean hasDefaultMapper = false;
        boolean hasReadOnly = false;
        for (FieldNode fn : cn.fields) {
            if ("mappings".equals(fn.name) && MAP_DESC.equals(fn.desc)) {
                mappingsField = fn;
            } else if ("data".equals(fn.name) && MAP_DESC.equals(fn.desc)) {
                dataField = fn;
            } else if ("DEFAULT_MAPPER".equals(fn.name) && TARGET_DESC.equals(fn.desc)) {
                hasDefaultMapper = true;
            } else if ("readOnly".equals(fn.name) && "Z".equals(fn.desc)) {
                hasReadOnly = true;
            }
        }
        if (mappingsField == null || dataField == null || !hasDefaultMapper || !hasReadOnly) {
            TurboConfig.warn("ReferenceMapper field mismatch; skipping ReferenceMapper patch");
            return null;
        }

        boolean hasPrivateCtor = false;
        MethodNode readStringMethod = null;
        MethodNode addMappingMethod = null;
        for (MethodNode mn : cn.methods) {
            if ("<init>".equals(mn.name) && "(ZLjava/lang/String;)V".equals(mn.desc)) {
                hasPrivateCtor = true;
            } else if ("read".equals(mn.name) && ("(Ljava/lang/String;)" + TARGET_DESC).equals(mn.desc)) {
                readStringMethod = mn;
            } else if ("addMapping".equals(mn.name)
                    && "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"
                            .equals(mn.desc)) {
                addMappingMethod = mn;
            }
        }
        if (!hasPrivateCtor || readStringMethod == null || addMappingMethod == null) {
            TurboConfig.warn("ReferenceMapper method mismatch; skipping ReferenceMapper patch");
            return null;
        }

        mappingsField.access &= ~ACC_FINAL;
        dataField.access &= ~ACC_FINAL;

        patchReadString(readStringMethod);
        patchAddMapping(addMappingMethod);

        TurboConfig.debugLog("Patched " + TARGET);
        return ClassPatcher.writeFrames(loader, cn);
    }

    private static void patchReadString(MethodNode mn) {
        int cachedLocal = mn.maxLocals;
        int retLocal = mn.maxLocals + 1;
        Type targetType = Type.getObjectType(TARGET);

        // Before every original ARETURN: if ret != null && !ret.readOnly, compact & cache its maps.
        for (AbstractInsnNode insn : mn.instructions.toArray()) {
            if (insn.getOpcode() == ARETURN) {
                InsnList beforeRet = new InsnList();
                LabelNode skipCache = new LabelNode();
                beforeRet.add(new VarInsnNode(ASTORE, retLocal));
                beforeRet.add(new VarInsnNode(ALOAD, retLocal));
                beforeRet.add(new JumpInsnNode(IFNULL, skipCache));
                beforeRet.add(new VarInsnNode(ALOAD, retLocal));
                beforeRet.add(new FieldInsnNode(GETFIELD, TARGET, "readOnly", "Z"));
                beforeRet.add(new JumpInsnNode(IFNE, skipCache));

                beforeRet.add(new LdcInsnNode(targetType));
                beforeRet.add(new VarInsnNode(ALOAD, 0));
                beforeRet.add(new VarInsnNode(ALOAD, retLocal));
                beforeRet.add(new FieldInsnNode(GETFIELD, TARGET, "mappings", MAP_DESC));
                beforeRet.add(new VarInsnNode(ALOAD, retLocal));
                beforeRet.add(new FieldInsnNode(GETFIELD, TARGET, "data", MAP_DESC));
                beforeRet.add(new MethodInsnNode(
                        INVOKESTATIC,
                        CACHE_CLASS,
                        "compactAndStore",
                        "(Ljava/lang/Class;Ljava/lang/String;" + MAP_DESC + MAP_DESC + ")Ljava/lang/Object;",
                        false));
                beforeRet.add(new VarInsnNode(ASTORE, cachedLocal));

                beforeRet.add(new VarInsnNode(ALOAD, retLocal));
                beforeRet.add(new VarInsnNode(ALOAD, cachedLocal));
                beforeRet.add(new MethodInsnNode(
                        INVOKESTATIC, CACHE_CLASS, "mappingsOf", "(Ljava/lang/Object;)" + MAP_DESC, false));
                beforeRet.add(new FieldInsnNode(PUTFIELD, TARGET, "mappings", MAP_DESC));

                beforeRet.add(new VarInsnNode(ALOAD, retLocal));
                beforeRet.add(new VarInsnNode(ALOAD, cachedLocal));
                beforeRet.add(new MethodInsnNode(
                        INVOKESTATIC, CACHE_CLASS, "dataOf", "(Ljava/lang/Object;)" + MAP_DESC, false));
                beforeRet.add(new FieldInsnNode(PUTFIELD, TARGET, "data", MAP_DESC));

                beforeRet.add(skipCache);
                beforeRet.add(new VarInsnNode(ALOAD, retLocal));
                mn.instructions.insertBefore(insn, beforeRet);
            }
        }

        // Fast-path cache hit at method entry scoped by ReferenceMapper.class:
        InsnList head = new InsnList();
        LabelNode missLabel = new LabelNode();
        head.add(new LdcInsnNode(targetType));
        head.add(new VarInsnNode(ALOAD, 0));
        head.add(new MethodInsnNode(
                INVOKESTATIC, CACHE_CLASS, "get", "(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Object;", false));
        head.add(new InsnNode(DUP));
        head.add(new VarInsnNode(ASTORE, cachedLocal));
        head.add(new JumpInsnNode(IFNULL, missLabel));

        head.add(new TypeInsnNode(NEW, TARGET));
        head.add(new InsnNode(DUP));
        head.add(new InsnNode(ICONST_0));
        head.add(new VarInsnNode(ALOAD, 0));
        head.add(new MethodInsnNode(INVOKESPECIAL, TARGET, "<init>", "(ZLjava/lang/String;)V", false));

        head.add(new InsnNode(DUP));
        head.add(new VarInsnNode(ALOAD, cachedLocal));
        head.add(new MethodInsnNode(INVOKESTATIC, CACHE_CLASS, "mappingsOf", "(Ljava/lang/Object;)" + MAP_DESC, false));
        head.add(new FieldInsnNode(PUTFIELD, TARGET, "mappings", MAP_DESC));

        head.add(new InsnNode(DUP));
        head.add(new VarInsnNode(ALOAD, cachedLocal));
        head.add(new MethodInsnNode(INVOKESTATIC, CACHE_CLASS, "dataOf", "(Ljava/lang/Object;)" + MAP_DESC, false));
        head.add(new FieldInsnNode(PUTFIELD, TARGET, "data", MAP_DESC));

        head.add(new InsnNode(ARETURN));
        head.add(missLabel);
        mn.instructions.insert(head);
    }

    private static void patchAddMapping(MethodNode mn) {
        // Copy-on-write only the table actually mutated by addMapping(context, className, reference, newReference):
        // if (!this.readOnly && reference != null && newReference != null) {
        //     if (context == null) {
        //         this.mappings = RefmapCache.ensureMutableMappings(this.mappings);
        //     } else {
        //         this.data = RefmapCache.ensureMutableData(this.data);
        //     }
        // }
        InsnList head = new InsnList();
        LabelNode copyData = new LabelNode();
        LabelNode done = new LabelNode();

        head.add(new VarInsnNode(ALOAD, 0));
        head.add(new FieldInsnNode(GETFIELD, TARGET, "readOnly", "Z"));
        head.add(new JumpInsnNode(IFNE, done));
        head.add(new VarInsnNode(ALOAD, 3));
        head.add(new JumpInsnNode(IFNULL, done));
        head.add(new VarInsnNode(ALOAD, 4));
        head.add(new JumpInsnNode(IFNULL, done));

        head.add(new VarInsnNode(ALOAD, 1));
        head.add(new JumpInsnNode(IFNONNULL, copyData));

        head.add(new VarInsnNode(ALOAD, 0));
        head.add(new VarInsnNode(ALOAD, 0));
        head.add(new FieldInsnNode(GETFIELD, TARGET, "mappings", MAP_DESC));
        head.add(new MethodInsnNode(
                INVOKESTATIC, CACHE_CLASS, "ensureMutableMappings", "(" + MAP_DESC + ")" + MAP_DESC, false));
        head.add(new FieldInsnNode(PUTFIELD, TARGET, "mappings", MAP_DESC));
        head.add(new JumpInsnNode(GOTO, done));

        head.add(copyData);
        head.add(new VarInsnNode(ALOAD, 0));
        head.add(new VarInsnNode(ALOAD, 0));
        head.add(new FieldInsnNode(GETFIELD, TARGET, "data", MAP_DESC));
        head.add(new MethodInsnNode(
                INVOKESTATIC, CACHE_CLASS, "ensureMutableData", "(" + MAP_DESC + ")" + MAP_DESC, false));
        head.add(new FieldInsnNode(PUTFIELD, TARGET, "data", MAP_DESC));

        head.add(done);
        mn.instructions.insert(head);
    }
}
