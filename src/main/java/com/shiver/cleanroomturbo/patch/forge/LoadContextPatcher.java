package com.shiver.cleanroomturbo.patch.forge;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Patches {@code LoadController}, {@code Loader}, and {@code EventBus$ContextSetterEventListener}
 * so saving/restoring the active mod container around {@code IContextSetter} event dispatch reads
 * the raw {@code LoadController.activeContainer} field directly instead of invoking
 * {@code StackWalker.walk()} on every listener when {@code activeContainer == null}.
 */
public final class LoadContextPatcher implements Opcodes {

    public static final String TARGET_LOAD_CONTROLLER = "net/minecraftforge/fml/common/LoadController";
    public static final String TARGET_LOADER = "net/minecraftforge/fml/common/Loader";
    public static final String TARGET_CONTEXT_SETTER =
            "net/minecraftforge/fml/common/eventhandler/EventBus$ContextSetterEventListener";

    private static final String MOD_CONTAINER_DESC = "Lnet/minecraftforge/fml/common/ModContainer;";
    private static final String LOAD_CONTROLLER_DESC = "L" + TARGET_LOAD_CONTROLLER + ";";
    private static final String RAW_LC_METHOD = "ct$rawActiveContainer";
    private static final String RAW_LOADER_METHOD = "ct$rawActiveModContainer";

    private LoadContextPatcher() {}

    public static final class LoadControllerPatcher implements ClassPatcher {
        @Override
        public String targetInternalName() {
            return TARGET_LOAD_CONTROLLER;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isEventBusEnabled()
                    || TurboConfig.isDiskCacheEnabled()
                    || TurboConfig.isCleanmixMemoryEnabled()
                    || TurboConfig.isClassloaderEnabled();
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            ClassNode cn = ClassPatcher.readTree(basicClass);
            for (MethodNode method : cn.methods) {
                if (method.name.equals("distributeStateMessage")
                        && method.desc.equals("(Lnet/minecraftforge/fml/common/LoaderState;[Ljava/lang/Object;)V")) {
                    for (AbstractInsnNode insn : method.instructions.toArray()) {
                        if (insn.getOpcode() == RETURN) {
                            InsnList hook = new InsnList();
                            hook.add(new VarInsnNode(ALOAD, 1));
                            hook.add(new MethodInsnNode(
                                    INVOKESTATIC,
                                    "com/shiver/cleanroomturbo/runtime/cache/RuntimeDiskCaches",
                                    "onLoaderState",
                                    "(Ljava/lang/Object;)V",
                                    false));
                            method.instructions.insertBefore(insn, hook);
                        }
                    }
                }
            }
            if (!TurboConfig.isEventBusEnabled()) {
                return ClassPatcher.writeFrames(loader, cn);
            }
            boolean hasField = false;
            for (FieldNode fn : cn.fields) {
                if ("activeContainer".equals(fn.name) && MOD_CONTAINER_DESC.equals(fn.desc)) {
                    hasField = true;
                    break;
                }
            }
            if (!hasField) {
                TurboConfig.warn("LoadController.activeContainer field not found; skipping LoadContext patch");
                return null;
            }
            if (cn.methods.stream().noneMatch(m -> RAW_LC_METHOD.equals(m.name))) {
                MethodVisitor mv = cn.visitMethod(ACC_PUBLIC, RAW_LC_METHOD, "()" + MOD_CONTAINER_DESC, null, null);
                mv.visitCode();
                mv.visitVarInsn(ALOAD, 0);
                mv.visitFieldInsn(GETFIELD, TARGET_LOAD_CONTROLLER, "activeContainer", MOD_CONTAINER_DESC);
                mv.visitInsn(ARETURN);
                mv.visitMaxs(1, 1);
                mv.visitEnd();
            }
            TurboConfig.debugLog("Patched " + TARGET_LOAD_CONTROLLER);
            return ClassPatcher.writeFrames(loader, cn);
        }
    }

    public static final class LoaderPatcher implements ClassPatcher {
        @Override
        public String targetInternalName() {
            return TARGET_LOADER;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isEventBusEnabled();
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            ClassNode cn = ClassPatcher.readTree(basicClass);
            boolean hasField = false;
            for (FieldNode fn : cn.fields) {
                if ("modController".equals(fn.name) && LOAD_CONTROLLER_DESC.equals(fn.desc)) {
                    hasField = true;
                    break;
                }
            }
            if (!hasField) {
                TurboConfig.warn("Loader.modController field not found; skipping LoadContext patch");
                return null;
            }
            if (cn.methods.stream().noneMatch(m -> RAW_LOADER_METHOD.equals(m.name))) {
                MethodVisitor mv = cn.visitMethod(ACC_PUBLIC, RAW_LOADER_METHOD, "()" + MOD_CONTAINER_DESC, null, null);
                mv.visitCode();
                mv.visitVarInsn(ALOAD, 0);
                mv.visitFieldInsn(GETFIELD, TARGET_LOADER, "modController", LOAD_CONTROLLER_DESC);
                mv.visitInsn(DUP);
                Label isNull = new Label();
                mv.visitJumpInsn(IFNULL, isNull);
                mv.visitMethodInsn(
                        INVOKEVIRTUAL, TARGET_LOAD_CONTROLLER, RAW_LC_METHOD, "()" + MOD_CONTAINER_DESC, false);
                mv.visitInsn(ARETURN);
                mv.visitLabel(isNull);
                mv.visitInsn(POP);
                mv.visitInsn(ACONST_NULL);
                mv.visitInsn(ARETURN);
                mv.visitMaxs(2, 1);
                mv.visitEnd();
            }
            TurboConfig.debugLog("Patched " + TARGET_LOADER);
            return ClassPatcher.writeFrames(loader, cn);
        }
    }

    public static final class ContextSetterListenerPatcher implements ClassPatcher {
        @Override
        public String targetInternalName() {
            return TARGET_CONTEXT_SETTER;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isEventBusEnabled();
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            ClassNode cn = ClassPatcher.readTree(basicClass);
            boolean patched = false;
            for (MethodNode mn : cn.methods) {
                if ("invoke".equals(mn.name)
                        && "(Lnet/minecraftforge/fml/common/eventhandler/Event;)V".equals(mn.desc)) {
                    for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                        if (insn instanceof MethodInsnNode min
                                && TARGET_LOADER.equals(min.owner)
                                && "activeModContainer".equals(min.name)
                                && ("()" + MOD_CONTAINER_DESC).equals(min.desc)) {
                            min.name = RAW_LOADER_METHOD;
                            patched = true;
                        }
                    }
                    break;
                }
            }
            if (!patched) {
                TurboConfig.warn("ContextSetterEventListener.invoke mismatch; skipping LoadContext patch");
                return null;
            }
            TurboConfig.debugLog("Patched " + TARGET_CONTEXT_SETTER);
            return ClassPatcher.writeFrames(loader, cn);
        }
    }
}
