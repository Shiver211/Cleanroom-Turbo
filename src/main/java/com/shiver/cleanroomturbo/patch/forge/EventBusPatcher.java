package com.shiver.cleanroomturbo.patch.forge;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Patches {@code net.minecraftforge.fml.common.eventhandler.EventBus#register(Object)} to replace
 * Cleanroom's {@code forceClassLoadingForDeclaredMethods} + {@code supers.stream().map(getDeclaredMethod)}
 * loop with {@link com.shiver.cleanroomturbo.runtime.forge.EventBusRuntimeHelper#findSubscribeMethods}.
 * <p>
 * Eliminates tens of thousands of {@link NoSuchMethodException} stack trace captures during startup
 * while keeping {@code listeners.containsKey}, {@code activeModContainer}, {@code listenerOwners.put},
 * {@code supers} collection, and {@code private void register(Class, Object, Method, ModContainer)} untouched.
 */
public final class EventBusPatcher implements ClassPatcher, Opcodes {

    public static final String TARGET = "net/minecraftforge/fml/common/eventhandler/EventBus";
    private static final String HELPER = "com/shiver/cleanroomturbo/runtime/forge/EventBusRuntimeHelper";
    private static final String SUBSCRIBE_EVENT_DESC = "Lnet/minecraftforge/fml/common/eventhandler/SubscribeEvent;";
    private static final String EVENT_DESC = "Lnet/minecraftforge/fml/common/eventhandler/Event;";
    private static final String PRIVATE_REGISTER_DESC =
            "(Ljava/lang/Class;Ljava/lang/Object;Ljava/lang/reflect/Method;Lnet/minecraftforge/fml/common/ModContainer;)V";

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isEventBusEnabled();
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] basicClass) {
        ClassNode cn = ClassPatcher.readTree(basicClass);

        boolean hasPrivateRegister =
                cn.methods.stream().anyMatch(m -> "register".equals(m.name) && PRIVATE_REGISTER_DESC.equals(m.desc));
        if (!hasPrivateRegister) {
            TurboConfig.warn("EventBus private register helper not found; skipping EventBus patch");
            return null;
        }

        for (MethodNode mn : cn.methods) {
            if ("register".equals(mn.name) && "(Ljava/lang/Object;)V".equals(mn.desc)) {
                if (patchRegisterMethod(mn)) {
                    TurboConfig.debugLog("Patched " + TARGET + ".register(Object)");
                    return ClassPatcher.writeFrames(loader, cn);
                }
                break;
            }
        }

        TurboConfig.warn("EventBus.register(Object) structure mismatch; skipping EventBus patch");
        return null;
    }

    private static boolean patchRegisterMethod(MethodNode mn) {
        // Locate `scanTarget.getMethods()` (which follows setup of locals:
        //   slot 0: this
        //   slot 1: target (Object)
        //   slot 2: activeModContainer (ModContainer)
        //   slot 3: isStatic (boolean)
        //   slot 4: supers (Set<? extends Class<?>>)
        //   slot 5: scanTarget (Class<?>))
        MethodInsnNode getMethodsCall = null;
        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode min
                    && "java/lang/Class".equals(min.owner)
                    && "getMethods".equals(min.name)
                    && "()[Ljava/lang/reflect/Method;".equals(min.desc)) {
                getMethodsCall = min;
                break;
            }
        }
        if (getMethodsCall == null) {
            return false;
        }

        // Verify the instruction right before `getMethods()` is `ALOAD <scanTargetSlot>`
        AbstractInsnNode loadScanTarget = getMethodsCall.getPrevious();
        if (!(loadScanTarget instanceof VarInsnNode scanTargetLoad) || scanTargetLoad.getOpcode() != ALOAD) {
            return false;
        }
        int scanTargetSlot = scanTargetLoad.var;

        // Verify the method actually calls `this.register(Class, Object, Method, ModContainer)` and
        // determine the exact local slots used for `activeModContainer` (slot 2), `isStatic`, and `supers`
        // by inspecting the bytecode before `loadScanTarget` and at the `private register` call.
        int ownerSlot = -1;
        for (AbstractInsnNode insn = getMethodsCall.getNext(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode min
                    && TARGET.equals(min.owner)
                    && "register".equals(min.name)
                    && PRIVATE_REGISTER_DESC.equals(min.desc)) {
                if (insn.getPrevious() instanceof VarInsnNode ownerLoad && ownerLoad.getOpcode() == ALOAD) {
                    ownerSlot = ownerLoad.var;
                }
                break;
            }
        }
        if (ownerSlot < 0) {
            return false;
        }

        int isStaticSlot = -1;
        int supersSlot = -1;
        for (AbstractInsnNode insn = mn.instructions.getFirst();
                insn != null && insn != loadScanTarget;
                insn = insn.getNext()) {
            if (insn instanceof VarInsnNode vin) {
                if (vin.getOpcode() == ISTORE) {
                    isStaticSlot = vin.var;
                }
            } else if (insn instanceof MethodInsnNode min
                    && "rawTypes".equals(min.name)
                    && "()Ljava/util/Set;".equals(min.desc)
                    && min.getNext() instanceof VarInsnNode vin
                    && vin.getOpcode() == ASTORE) {
                supersSlot = vin.var;
            }
        }
        if (isStaticSlot < 0 || supersSlot < 0) {
            return false;
        }

        // Remove all instructions from `loadScanTarget` to the end of the method, and remove any
        // try-catch blocks that start at or after `loadScanTarget` (such as the NoSuchMethodException handler).
        LabelNode cutMarker = new LabelNode();
        mn.instructions.insertBefore(loadScanTarget, cutMarker);

        // Identify labels that will be removed so we can drop dead try-catch entries cleanly.
        Set<LabelNode> removedLabels = new HashSet<>();
        AbstractInsnNode cursor = loadScanTarget;
        while (cursor != null) {
            AbstractInsnNode next = cursor.getNext();
            if (cursor instanceof LabelNode ln) {
                removedLabels.add(ln);
            }
            mn.instructions.remove(cursor);
            cursor = next;
        }
        if (mn.tryCatchBlocks != null) {
            Iterator<TryCatchBlockNode> it = mn.tryCatchBlocks.iterator();
            while (it.hasNext()) {
                TryCatchBlockNode tcb = it.next();
                if (removedLabels.contains(tcb.start)
                        || removedLabels.contains(tcb.end)
                        || removedLabels.contains(tcb.handler)) {
                    it.remove();
                }
            }
        }
        // Clear stale local variable metadata referencing removed labels
        if (mn.localVariables != null) {
            mn.localVariables.clear();
        }

        // Allocate fresh local slots above all preserved slots.
        int baseSlot = Math.max(Math.max(scanTargetSlot, ownerSlot), Math.max(isStaticSlot, supersSlot)) + 1;
        int methodsArrSlot = baseSlot;
        int lenSlot = baseSlot + 1;
        int idxSlot = baseSlot + 2;
        int methodSlot = baseSlot + 3;

        // Emit replacement loop:
        //   Method[] methods = EventBusRuntimeHelper.findSubscribeMethods(
        //       scanTarget, supers, isStatic, SubscribeEvent.class, Event.class);
        //   for (int i = 0, len = methods.length; i < len; i++) {
        //       Method real = methods[i];
        //       this.register(real.getParameterTypes()[0], target, real, activeModContainer);
        //   }
        //   return;
        InsnList replacement = new InsnList();
        LabelNode loopHead = new LabelNode();
        LabelNode loopEnd = new LabelNode();

        replacement.add(new VarInsnNode(ALOAD, scanTargetSlot));
        replacement.add(new VarInsnNode(ALOAD, supersSlot));
        replacement.add(new VarInsnNode(ILOAD, isStaticSlot));
        replacement.add(new LdcInsnNode(Type.getType(SUBSCRIBE_EVENT_DESC)));
        replacement.add(new LdcInsnNode(Type.getType(EVENT_DESC)));
        replacement.add(new MethodInsnNode(
                INVOKESTATIC,
                HELPER,
                "findSubscribeMethods",
                "(Ljava/lang/Class;Ljava/util/Set;ZLjava/lang/Class;Ljava/lang/Class;)[Ljava/lang/reflect/Method;",
                false));
        replacement.add(new VarInsnNode(ASTORE, methodsArrSlot));

        replacement.add(new VarInsnNode(ALOAD, methodsArrSlot));
        replacement.add(new InsnNode(ARRAYLENGTH));
        replacement.add(new VarInsnNode(ISTORE, lenSlot));
        replacement.add(new InsnNode(ICONST_0));
        replacement.add(new VarInsnNode(ISTORE, idxSlot));

        replacement.add(loopHead);
        replacement.add(new VarInsnNode(ILOAD, idxSlot));
        replacement.add(new VarInsnNode(ILOAD, lenSlot));
        replacement.add(new JumpInsnNode(IF_ICMPGE, loopEnd));

        replacement.add(new VarInsnNode(ALOAD, methodsArrSlot));
        replacement.add(new VarInsnNode(ILOAD, idxSlot));
        replacement.add(new InsnNode(AALOAD));
        replacement.add(new VarInsnNode(ASTORE, methodSlot));

        // this.register(real.getParameterTypes()[0], target, real, activeModContainer);
        replacement.add(new VarInsnNode(ALOAD, 0));
        replacement.add(new VarInsnNode(ALOAD, methodSlot));
        replacement.add(new MethodInsnNode(
                INVOKEVIRTUAL, "java/lang/reflect/Method", "getParameterTypes", "()[Ljava/lang/Class;", false));
        replacement.add(new InsnNode(ICONST_0));
        replacement.add(new InsnNode(AALOAD));
        replacement.add(new VarInsnNode(ALOAD, 1));
        replacement.add(new VarInsnNode(ALOAD, methodSlot));
        replacement.add(new VarInsnNode(ALOAD, ownerSlot));
        replacement.add(new MethodInsnNode(INVOKEVIRTUAL, TARGET, "register", PRIVATE_REGISTER_DESC, false));

        replacement.add(new IincInsnNode(idxSlot, 1));
        replacement.add(new JumpInsnNode(GOTO, loopHead));

        replacement.add(loopEnd);
        replacement.add(new InsnNode(RETURN));

        mn.instructions.insert(cutMarker, replacement);
        mn.instructions.remove(cutMarker);
        return true;
    }
}
