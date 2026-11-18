package com.shiver.cleanroomturbo.patch;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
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
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Patches {@code CleanroomModDiscoverer} and {@code JarDiscoverer} to pre-parse mod JAR
 * {@code ASMModParser}s concurrently while replaying container creation and {@code ASMDataTable}
 * updates in exact original order on the main loading thread, plus replaces regex matching in
 * {@code JarDiscoverer.findClassesASM} with allocation-free scanning.
 */
public final class ModDiscoveryPatcher implements Opcodes {

    public static final String TARGET_DISCOVERER = "com/cleanroommc/discovery/CleanroomModDiscoverer";
    public static final String TARGET_JAR_DISCOVERER = "net/minecraftforge/fml/common/discovery/JarDiscoverer";
    private static final String HELPER = "com/shiver/cleanroomturbo/runtime/ModDiscoveryRuntimeHelper";
    private static final String PRE_SCANNED = HELPER + "$PreScannedJar";
    private static final String PARSED_ENTRY = HELPER + "$ParsedEntry";

    private ModDiscoveryPatcher() {
    }

    public static final class CleanroomDiscovererPatcher implements ClassPatcher {
        @Override
        public String targetInternalName() {
            return TARGET_DISCOVERER;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isDiscovererEnabled();
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            ClassNode cn = ClassPatcher.readTree(basicClass);
            for (MethodNode mn : java.util.List.copyOf(cn.methods)) {
                if ("exploreModCandidates".equals(mn.name)
                        && "(Ljava/util/List;Ljava/util/List;)Ljava/util/List;".equals(mn.desc)) {
                    InsnList pre = new InsnList();
                    pre.add(new VarInsnNode(ALOAD, 1));
                    pre.add(new VarInsnNode(ALOAD, 0));
                    pre.add(new FieldInsnNode(GETFIELD, TARGET_DISCOVERER, "asmDataTable",
                            "Lnet/minecraftforge/fml/common/discovery/ASMDataTable;"));
                    pre.add(new MethodInsnNode(INVOKESTATIC, HELPER, "preScanCandidates",
                            "(Ljava/util/List;Ljava/lang/Object;)V", false));
                    mn.instructions.insert(pre);

                    for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                        int op = insn.getOpcode();
                        if (op == ARETURN || op == ATHROW) {
                            InsnList clr = new InsnList();
                            clr.add(new MethodInsnNode(INVOKESTATIC, HELPER, "clearPreScanned", "()V", false));
                            mn.instructions.insertBefore(insn, clr);
                        }
                    }
                    TurboConfig.debugLog("Patched " + TARGET_DISCOVERER);
                    return ClassPatcher.writeFrames(loader, cn);
                }
            }
            return null;
        }
    }

    public static final class JarDiscovererPatcher implements ClassPatcher {
        @Override
        public String targetInternalName() {
            return TARGET_JAR_DISCOVERER;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isDiscovererEnabled();
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            ClassNode cn = ClassPatcher.readTree(basicClass);
            boolean patchedDiscover = false;
            boolean patchedRegex = false;

            for (MethodNode mn : java.util.List.copyOf(cn.methods)) {
                if ("discover".equals(mn.name)
                        && "(Lnet/minecraftforge/fml/common/discovery/ModCandidate;Lnet/minecraftforge/fml/common/discovery/ASMDataTable;)Ljava/util/List;".equals(mn.desc)) {
                    patchedDiscover = patchDiscover(cn, mn);
                } else if ("findClassesASM".equals(mn.name)) {
                    patchedRegex = patchClassFileRegex(mn);
                }
            }

            if (!patchedDiscover && !patchedRegex) {
                return null;
            }
            TurboConfig.debugLog("Patched " + TARGET_JAR_DISCOVERER);
            return ClassPatcher.writeFrames(loader, cn);
        }

        private static boolean patchDiscover(ClassNode cn, MethodNode mn) {
            addConsumeHelper(cn);

            // Insert check right AFTER `ArrayList foundMods = Lists.newArrayList()` (slot 3):
            // PreScannedJar pre = ModDiscoveryRuntimeHelper.takePreScanned(candidate.getModContainer());
            // if (pre != null) { ct$consumePreScanned(candidate, table, foundMods, pre); return foundMods; }
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof VarInsnNode vn && vn.getOpcode() == ASTORE && vn.var == 3) {
                    InsnList check = new InsnList();
                    LabelNode fallback = new LabelNode();
                    check.add(new VarInsnNode(ALOAD, 1));
                    check.add(new MethodInsnNode(INVOKEVIRTUAL, "net/minecraftforge/fml/common/discovery/ModCandidate",
                            "getModContainer", "()Ljava/io/File;", false));
                    check.add(new MethodInsnNode(INVOKESTATIC, HELPER, "takePreScanned",
                            "(Ljava/io/File;)L" + PRE_SCANNED + ";", false));
                    check.add(new InsnNode(DUP));
                    check.add(new JumpInsnNode(IFNULL, fallback));

                    check.add(new VarInsnNode(ALOAD, 1)); // candidate
                    check.add(new VarInsnNode(ALOAD, 2)); // table
                    check.add(new VarInsnNode(ALOAD, 3)); // foundMods
                    check.add(new MethodInsnNode(INVOKESTATIC, TARGET_JAR_DISCOVERER, "ct$consumePreScanned",
                            "(L" + PRE_SCANNED + ";Lnet/minecraftforge/fml/common/discovery/ModCandidate;Lnet/minecraftforge/fml/common/discovery/ASMDataTable;Ljava/util/List;)V",
                            false));
                    check.add(new VarInsnNode(ALOAD, 3));
                    check.add(new InsnNode(ARETURN));

                    check.add(fallback);
                    check.add(new InsnNode(POP));
                    mn.instructions.insert(vn, check);
                    return true;
                }
            }
            return false;
        }

        private static void addConsumeHelper(ClassNode cn) {
            for (MethodNode m : cn.methods) {
                if ("ct$consumePreScanned".equals(m.name)) {
                    return;
                }
            }
            MethodVisitor mv = cn.visitMethod(ACC_PRIVATE | ACC_STATIC, "ct$consumePreScanned",
                    "(L" + PRE_SCANNED + ";Lnet/minecraftforge/fml/common/discovery/ModCandidate;Lnet/minecraftforge/fml/common/discovery/ASMDataTable;Ljava/util/List;)V",
                    null, null);
            mv.visitCode();

            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, PRE_SCANNED, "metadataCollection", "Ljava/lang/Object;");
            mv.visitTypeInsn(CHECKCAST, "net/minecraftforge/fml/common/MetadataCollection");
            mv.visitVarInsn(ASTORE, 4); // mc

            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, PRE_SCANNED, "entries", "Ljava/util/List;");
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "iterator", "()Ljava/util/Iterator;", true);
            mv.visitVarInsn(ASTORE, 5);

            Label loop = new Label();
            Label done = new Label();
            mv.visitLabel(loop);
            mv.visitVarInsn(ALOAD, 5);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true);
            mv.visitJumpInsn(IFEQ, done);
            mv.visitVarInsn(ALOAD, 5);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true);
            mv.visitTypeInsn(CHECKCAST, PARSED_ENTRY);
            mv.visitVarInsn(ASTORE, 6);

            mv.visitVarInsn(ALOAD, 6);
            mv.visitFieldInsn(GETFIELD, PARSED_ENTRY, "entryName", "Ljava/lang/String;");
            mv.visitVarInsn(ASTORE, 7);

            mv.visitVarInsn(ALOAD, 6);
            mv.visitFieldInsn(GETFIELD, PARSED_ENTRY, "parser", "Ljava/lang/Object;");
            mv.visitTypeInsn(CHECKCAST, "net/minecraftforge/fml/common/discovery/asm/ASMModParser");
            mv.visitVarInsn(ASTORE, 8);

            // candidate.addClassEntry(entryName);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitVarInsn(ALOAD, 7);
            mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraftforge/fml/common/discovery/ModCandidate",
                    "addClassEntry", "(Ljava/lang/String;)V", false);

            // parser.sendToTable(table, candidate);
            mv.visitVarInsn(ALOAD, 8);
            mv.visitVarInsn(ALOAD, 2);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraftforge/fml/common/discovery/asm/ASMModParser",
                    "sendToTable", "(Lnet/minecraftforge/fml/common/discovery/ASMDataTable;Lnet/minecraftforge/fml/common/discovery/ModCandidate;)V", false);

            // ModContainer container = ModContainerFactory.instance().build(parser, candidate.getModContainer(), candidate);
            mv.visitMethodInsn(INVOKESTATIC, "net/minecraftforge/fml/common/ModContainerFactory",
                    "instance", "()Lnet/minecraftforge/fml/common/ModContainerFactory;", false);
            mv.visitVarInsn(ALOAD, 8);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraftforge/fml/common/discovery/ModCandidate",
                    "getModContainer", "()Ljava/io/File;", false);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraftforge/fml/common/ModContainerFactory",
                    "build", "(Lnet/minecraftforge/fml/common/discovery/asm/ASMModParser;Ljava/io/File;Lnet/minecraftforge/fml/common/discovery/ModCandidate;)Lnet/minecraftforge/fml/common/ModContainer;", false);
            mv.visitVarInsn(ASTORE, 9);

            mv.visitVarInsn(ALOAD, 9);
            mv.visitJumpInsn(IFNULL, loop);

            // table.addContainer(container); foundMods.add(container); container.bindMetadata(mc); container.setClassVersion(parser.getClassVersion());
            mv.visitVarInsn(ALOAD, 2);
            mv.visitVarInsn(ALOAD, 9);
            mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraftforge/fml/common/discovery/ASMDataTable",
                    "addContainer", "(Lnet/minecraftforge/fml/common/ModContainer;)V", false);

            mv.visitVarInsn(ALOAD, 3);
            mv.visitVarInsn(ALOAD, 9);
            mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z", true);
            mv.visitInsn(POP);

            mv.visitVarInsn(ALOAD, 9);
            mv.visitVarInsn(ALOAD, 4);
            mv.visitMethodInsn(INVOKEINTERFACE, "net/minecraftforge/fml/common/ModContainer",
                    "bindMetadata", "(Lnet/minecraftforge/fml/common/MetadataCollection;)V", true);

            mv.visitVarInsn(ALOAD, 9);
            mv.visitVarInsn(ALOAD, 8);
            mv.visitMethodInsn(INVOKEVIRTUAL, "net/minecraftforge/fml/common/discovery/asm/ASMModParser",
                    "getClassVersion", "()I", false);
            mv.visitMethodInsn(INVOKEINTERFACE, "net/minecraftforge/fml/common/ModContainer",
                    "setClassVersion", "(I)V", true);

            mv.visitJumpInsn(GOTO, loop);

            mv.visitLabel(done);
            mv.visitInsn(RETURN);
            mv.visitMaxs(5, 10);
            mv.visitEnd();
        }

        private static boolean patchClassFileRegex(MethodNode mn) {
            // Replace `GETSTATIC classFile; <entryName>; INVOKEVIRTUAL Pattern.matcher; ASTORE 8; ALOAD 8; INVOKEVIRTUAL Matcher.matches`
            // with `<entryName>; INVOKESTATIC HELPER.isClassFileEntry(String)Z`
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof FieldInsnNode fin
                        && fin.getOpcode() == GETSTATIC
                        && "classFile".equals(fin.name)
                        && "Ljava/util/regex/Pattern;".equals(fin.desc)) {
                    // Find Matcher.matches after fin
                    AbstractInsnNode cur = fin.getNext();
                    MethodInsnNode matchesCall = null;
                    for (int steps = 0; cur != null && steps < 12; steps++, cur = cur.getNext()) {
                        if (cur instanceof MethodInsnNode min
                                && "java/util/regex/Matcher".equals(min.owner)
                                && "matches".equals(min.name)) {
                            matchesCall = min;
                            break;
                        }
                    }
                    if (matchesCall != null) {
                        // Look between fin and matcher() for the ZipEntry.getName() call (ends before Pattern.matcher)
                        MethodInsnNode matcherCall = null;
                        for (AbstractInsnNode c2 = fin.getNext(); c2 != null && c2 != matchesCall; c2 = c2.getNext()) {
                            if (c2 instanceof MethodInsnNode min
                                    && "java/util/regex/Pattern".equals(min.owner)
                                    && "matcher".equals(min.name)) {
                                matcherCall = min;
                                break;
                            }
                        }
                        if (matcherCall != null) {
                            // Remove GETSTATIC classFile, remove Pattern.matcher .. Matcher.matches, replace with isClassFileEntry!
                            AbstractInsnNode afterMatches = matchesCall.getNext();
                            AbstractInsnNode del = matcherCall;
                            while (del != null && del != afterMatches) {
                                AbstractInsnNode next = del.getNext();
                                mn.instructions.remove(del);
                                del = next;
                            }
                            mn.instructions.remove(fin);
                            mn.instructions.insertBefore(afterMatches, new MethodInsnNode(INVOKESTATIC, HELPER,
                                    "isClassFileEntry", "(Ljava/lang/String;)Z", false));
                            return true;
                        }
                    }
                }
            }
            return false;
        }
    }
}
