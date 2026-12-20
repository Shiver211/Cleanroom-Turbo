package com.shiver.cleanroomturbo.patch;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.runtime.bytecode.ClassFileScanner;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Contract and shared ASM helpers for bytecode class patchers.
 */
public interface ClassPatcher {

    String targetInternalName();

    boolean isEnabled();

    /** Optional mod-specific patchers do not block transformer detachment when the mod is absent. */
    default boolean isOptional() {
        return false;
    }

    /**
     * Transforms {@code basicClass}, or returns {@code null} if unchanged / skipped / fallback.
     */
    byte[] patch(ClassLoader loader, byte[] basicClass);

    static ClassNode readTree(byte[] basicClass) {
        ClassNode node = new ClassNode();
        new ClassReader(basicClass).accept(node, 0);
        return node;
    }

    static byte[] writeFrames(ClassLoader loader, ClassNode node) {
        ClassWriter cw = new TurboClassWriter(loader, ClassWriter.COMPUTE_FRAMES);
        node.accept(cw);
        return cw.toByteArray();
    }

    static byte[] writeMaxs(ClassNode node) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(cw);
        return cw.toByteArray();
    }

    /** Computes the next unused local variable slot in {@code mn}, accounting for wide types. */
    static int nextLocalSlot(MethodNode mn) {
        int next = (mn.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0;
        for (Type arg : Type.getArgumentTypes(mn.desc)) {
            next += arg.getSize();
        }
        next = Math.max(next, mn.maxLocals);
        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof VarInsnNode v) {
                int op = v.getOpcode();
                int width = (op == Opcodes.LLOAD
                                || op == Opcodes.DLOAD
                                || op == Opcodes.LSTORE
                                || op == Opcodes.DSTORE)
                        ? 2
                        : 1;
                next = Math.max(next, v.var + width);
            } else if (insn instanceof IincInsnNode iinc) {
                next = Math.max(next, iinc.var + 1);
            }
        }
        return next;
    }

    /**
     * Frame-computing {@link ClassWriter} that resolves superclass hierarchies from classfile headers
     * when possible, avoiding class initialization or recursive loading inside {@code transform()}.
     */
    final class TurboClassWriter extends ClassWriter {
        private final ClassLoader targetLoader;

        TurboClassWriter(ClassLoader loader, int flags) {
            super(flags);
            this.targetLoader = loader != null ? loader : ClassLoader.getSystemClassLoader();
        }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            if ("java/lang/Object".equals(type1) || "java/lang/Object".equals(type2)) {
                return "java/lang/Object";
            }
            if (type1.equals(type2)) {
                return type1;
            }
            try {
                // Collect ancestor chain of type1 via header scanning first (safe during transform)
                Set<String> ancestors1 = collectAncestors(type1);
                if (ancestors1 != null && ancestors1.contains(type2)) {
                    return type2;
                }
                if (ancestors1 != null) {
                    String cur = type2;
                    for (int guard = 0; cur != null && guard < 64; guard++) {
                        if (ancestors1.contains(cur)) {
                            return cur;
                        }
                        if ("java/lang/Object".equals(cur)) {
                            return "java/lang/Object";
                        }
                        cur = readSuperName(cur);
                    }
                }
            } catch (Throwable ignored) {
                // Fall back to reflection-free reflection below
            }
            try {
                Class<?> c1 = Class.forName(type1.replace('/', '.'), false, targetLoader);
                Class<?> c2 = Class.forName(type2.replace('/', '.'), false, targetLoader);
                if (c1.isAssignableFrom(c2)) {
                    return type1;
                }
                if (c2.isAssignableFrom(c1)) {
                    return type2;
                }
                if (c1.isInterface() || c2.isInterface()) {
                    return "java/lang/Object";
                }
                do {
                    c1 = c1.getSuperclass();
                } while (c1 != null && !c1.isAssignableFrom(c2));
                return c1 == null ? "java/lang/Object" : c1.getName().replace('.', '/');
            } catch (Throwable t) {
                TurboConfig.debugLog("TurboClassWriter fallback to java/lang/Object for " + type1 + " vs " + type2);
                return "java/lang/Object";
            }
        }

        private Set<String> collectAncestors(String type) {
            Set<String> set = new HashSet<>(16);
            String cur = type;
            for (int guard = 0; cur != null && guard < 64; guard++) {
                set.add(cur);
                if ("java/lang/Object".equals(cur)) {
                    return set;
                }
                String sup = readSuperName(cur);
                if (sup == null) {
                    return null; // fall back to Class.forName if any class resource unavailable
                }
                cur = sup;
            }
            return set;
        }

        private String readSuperName(String internalName) {
            String path = internalName + ".class";
            try (InputStream in = openClassStream(path)) {
                if (in == null) {
                    return null;
                }
                byte[] bytes = in.readAllBytes();
                ClassFileScanner.SuperHeader header = ClassFileScanner.readSuperAndInterfaces(bytes);
                return header == null ? null : header.superName;
            } catch (IOException ignored) {
                return null;
            }
        }

        private InputStream openClassStream(String resourcePath) {
            InputStream in = targetLoader.getResourceAsStream(resourcePath);
            if (in == null && targetLoader != ClassLoader.getSystemClassLoader()) {
                in = ClassLoader.getSystemResourceAsStream(resourcePath);
            }
            if (in == null) {
                in = Object.class.getResourceAsStream("/" + resourcePath);
            }
            return in;
        }
    }

    static boolean hasOpcodes() {
        return Opcodes.ASM9 != 0;
    }
}
