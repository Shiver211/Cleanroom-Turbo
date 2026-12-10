package com.shiver.cleanroomturbo.patch;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.runtime.Sha256;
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
 * Patches FML global transformers ({@code EventSubscriberTransformer}, {@code SideTransformer},
 * {@code EventSubscriptionTransformer}) to fast-skip classes with zero candidate annotations or
 * non-Event JDK superclasses.
 */
public final class FmlTransformerPatcher implements Opcodes {

    public static final String TARGET_SUBSCRIBER = "net/minecraftforge/fml/common/asm/transformers/EventSubscriberTransformer";
    public static final String TARGET_SIDE = "net/minecraftforge/fml/common/asm/transformers/SideTransformer";
    public static final String TARGET_SUBSCRIPTION = "net/minecraftforge/fml/common/asm/transformers/EventSubscriptionTransformer";

    private static final String HELPER = "com/shiver/cleanroomturbo/runtime/TransformerRuntimeHelper";

    private FmlTransformerPatcher() {
    }

    public static final class SubscriberPatcher implements ClassPatcher {
        private static final String STOCK_SHA256 = "fe33fc2eef25c1529ee8f7d29e297dc0e4de202e93199c7b97a6bb75c36e1f43";

        @Override
        public String targetInternalName() {
            return TARGET_SUBSCRIBER;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isTransformersEnabled();
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            boolean memo = TurboConfig.isTransformCacheEnabled() && STOCK_SHA256.equals(Sha256.of(basicClass));
            ClassNode cn = ClassPatcher.readTree(basicClass);
            for (MethodNode mn : cn.methods) {
                if ("transform".equals(mn.name) && "(Ljava/lang/String;Ljava/lang/String;[B)[B".equals(mn.desc)) {
                    if (memo) StockTransformMemo.add(cn, mn, mn.instructions.getFirst(), "ct$subscriberMemo", null);
                    InsnList prefix = new InsnList();
                    LabelNode doTransform = new LabelNode();
                    prefix.add(new VarInsnNode(ALOAD, 3));
                    prefix.add(new MethodInsnNode(INVOKESTATIC, HELPER, "containsSubscribeEvent", "([B)Z", false));
                    prefix.add(new JumpInsnNode(IFNE, doTransform));
                    prefix.add(new VarInsnNode(ALOAD, 3));
                    prefix.add(new InsnNode(ARETURN));
                    prefix.add(doTransform);
                    mn.instructions.insert(prefix);
                    TurboConfig.debugLog("Patched " + TARGET_SUBSCRIBER);
                    return ClassPatcher.writeFrames(loader, cn);
                }
            }
            return null;
        }
    }

    public static final class SidePatcher implements ClassPatcher {
        @Override
        public String targetInternalName() {
            return TARGET_SIDE;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isTransformersEnabled();
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            ClassNode cn = ClassPatcher.readTree(basicClass);
            boolean hasSideField = cn.fields.stream()
                    .anyMatch(f -> "SIDE".equals(f.name) && "Ljava/lang/String;".equals(f.desc));
            for (MethodNode mn : cn.methods) {
                if ("transform".equals(mn.name) && "(Ljava/lang/String;Ljava/lang/String;[B)[B".equals(mn.desc)) {
                    InsnList prefix = new InsnList();
                    LabelNode doTransform = new LabelNode();
                    prefix.add(new VarInsnNode(ALOAD, 3));
                    if (hasSideField) {
                        prefix.add(new org.objectweb.asm.tree.FieldInsnNode(
                                GETSTATIC, TARGET_SIDE, "SIDE", "Ljava/lang/String;"));
                        prefix.add(new MethodInsnNode(INVOKESTATIC, HELPER, "containsOtherSideOnly",
                                "([BLjava/lang/String;)Z", false));
                    } else {
                        prefix.add(new MethodInsnNode(INVOKESTATIC, HELPER, "containsSideOnly", "([B)Z", false));
                    }
                    prefix.add(new JumpInsnNode(IFNE, doTransform));
                    prefix.add(new VarInsnNode(ALOAD, 3));
                    prefix.add(new InsnNode(ARETURN));
                    prefix.add(doTransform);
                    mn.instructions.insert(prefix);
                    TurboConfig.debugLog("Patched " + TARGET_SIDE);
                    return ClassPatcher.writeFrames(loader, cn);
                }
            }
            return null;
        }
    }

    public static final class SubscriptionPatcher implements ClassPatcher {
        @Override
        public String targetInternalName() {
            return TARGET_SUBSCRIPTION;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isTransformersEnabled();
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            ClassNode cn = ClassPatcher.readTree(basicClass);
            for (MethodNode mn : cn.methods) {
                if ("transform".equals(mn.name) && "(Ljava/lang/String;Ljava/lang/String;[B)[B".equals(mn.desc)) {
                    if (patchSubscriptionMethod(mn)) {
                        TurboConfig.debugLog("Patched " + TARGET_SUBSCRIPTION);
                        return ClassPatcher.writeFrames(loader, cn);
                    }
                    break;
                }
            }
            TurboConfig.warn("EventSubscriptionTransformer signature mismatch; skipping patch");
            return null;
        }

        private static boolean patchSubscriptionMethod(MethodNode mn) {
            // Avoid compile-time constant folding so Shadow relocation of org.objectweb.asm does not rewrite the match target.
            String asmClassReader = String.join("/", "org", "objectweb", "asm", "ClassReader");
            AbstractInsnNode newClassReader = null;
            MethodInsnNode getSuperCall = null;
            MethodInsnNode isAssignableCall = null;
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (newClassReader == null && insn.getOpcode() == NEW
                        && insn instanceof TypeInsnNode tin && asmClassReader.equals(tin.desc)) {
                    newClassReader = tin;
                }
                if (insn instanceof MethodInsnNode min) {
                    if (asmClassReader.equals(min.owner) && "getSuperName".equals(min.name)) {
                        getSuperCall = min;
                    } else if ("java/lang/Class".equals(min.owner) && "isAssignableFrom".equals(min.name)) {
                        isAssignableCall = min;
                    }
                }
            }
            if (newClassReader == null || getSuperCall == null || isAssignableCall == null) {
                return false;
            }
            // Fast-skip non-Event classes BEFORE constructing `new ClassReader(basicClass)`
            InsnList earlyGuard = new InsnList();
            LabelNode needClassReader = new LabelNode();
            earlyGuard.add(new VarInsnNode(ALOAD, 0));
            earlyGuard.add(new MethodInsnNode(INVOKEVIRTUAL, "java/lang/Object", "getClass", "()Ljava/lang/Class;", false));
            earlyGuard.add(new MethodInsnNode(INVOKEVIRTUAL, "java/lang/Class", "getClassLoader", "()Ljava/lang/ClassLoader;", false));
            earlyGuard.add(new VarInsnNode(ALOAD, 3));
            earlyGuard.add(new MethodInsnNode(INVOKESTATIC, HELPER, "checkEventBytesFast",
                    "(Ljava/lang/ClassLoader;[B)I", false));
            earlyGuard.add(new JumpInsnNode(IFNE, needClassReader));
            earlyGuard.add(new VarInsnNode(ALOAD, 3));
            earlyGuard.add(new InsnNode(ARETURN));
            earlyGuard.add(needClassReader);
            mn.instructions.insertBefore(newClassReader, earlyGuard);
            String asmClassWriter = String.join("/", "org", "objectweb", "asm", "ClassWriter");
            AbstractInsnNode newClassWriter = null;
            for (AbstractInsnNode insn = isAssignableCall.getNext(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == NEW && insn instanceof TypeInsnNode tin && asmClassWriter.equals(tin.desc)) {
                    newClassWriter = tin;
                    break;
                }
            }
            if (newClassWriter == null) {
                return false;
            }
            AbstractInsnNode afterSuper = getSuperCall.getNext(); // ASTORE 5
            if (!(afterSuper instanceof VarInsnNode vStore) || vStore.getOpcode() != ASTORE) {
                return false;
            }
            int superVar = vStore.var;

            // Advance past ARETURN and any LabelNode/FrameNode/LineNumberNode so we insert into the
            // live non-null branch target, not into unreachable dead space before the jump label.
            AbstractInsnNode cursor = afterSuper.getNext();
            while (cursor != null && cursor.getOpcode() != ARETURN) {
                cursor = cursor.getNext();
            }
            if (cursor == null || cursor.getNext() == null) {
                return false;
            }
            AbstractInsnNode beforeLoadClass = cursor.getNext();
            while (beforeLoadClass != null && beforeLoadClass.getOpcode() < 0) {
                beforeLoadClass = beforeLoadClass.getNext();
            }
            if (beforeLoadClass == null) {
                return false;
            }

            LabelNode eventTarget = new LabelNode();
            mn.instructions.insertBefore(newClassWriter, eventTarget);

            // Fast header-based superclass check:
            //   0  -> definitely not Event: return basicClass immediately
            //   >0 -> confirmed Event subclass: jump directly to EventClassVisitor (skip ClassLoader.loadClass)
            //   <0 -> unknown (bytes unavailable): fall through to ClassLoader.loadClass fallback
            InsnList superGuard = new InsnList();
            LabelNode notZero = new LabelNode();
            superGuard.add(new VarInsnNode(ALOAD, 0));
            superGuard.add(new MethodInsnNode(INVOKEVIRTUAL, "java/lang/Object", "getClass", "()Ljava/lang/Class;", false));
            superGuard.add(new MethodInsnNode(INVOKEVIRTUAL, "java/lang/Class", "getClassLoader", "()Ljava/lang/ClassLoader;", false));
            superGuard.add(new VarInsnNode(ALOAD, superVar));
            superGuard.add(new MethodInsnNode(INVOKESTATIC, HELPER, "checkEventSuperFast",
                    "(Ljava/lang/ClassLoader;Ljava/lang/String;)I", false));
            superGuard.add(new InsnNode(DUP));
            superGuard.add(new JumpInsnNode(IFNE, notZero));
            superGuard.add(new InsnNode(POP));
            superGuard.add(new VarInsnNode(ALOAD, 3));
            superGuard.add(new InsnNode(ARETURN));
            superGuard.add(notZero);
            superGuard.add(new JumpInsnNode(IFGT, eventTarget));
            mn.instructions.insertBefore(beforeLoadClass, superGuard);

            // Right after `isAssignableFrom` leaves boolean on stack, duplicate and record result!
            InsnList record = new InsnList();
            record.add(new InsnNode(DUP));
            record.add(new VarInsnNode(ALOAD, superVar));
            record.add(new InsnNode(SWAP));
            record.add(new MethodInsnNode(INVOKESTATIC, HELPER, "recordEventSuper", "(Ljava/lang/String;Z)V", false));
            mn.instructions.insert(isAssignableCall, record);
            return true;
        }
    }
}
