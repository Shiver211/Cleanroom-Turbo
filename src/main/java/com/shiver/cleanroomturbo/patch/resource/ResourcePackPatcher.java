package com.shiver.cleanroomturbo.patch.resource;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Patches Minecraft client resource pack classes to eliminate high-frequency startup overhead:
 * <ul>
 *   <li>{@code FallbackResourceManager}: stackless {@code FileNotFoundException} on missing-resource probes</li>
 *   <li>{@code AbstractResourcePack}: direct string concatenation instead of
 *       {@code String.format("%s/%s/%s", ...)}</li>
 *   <li>{@code FileResourcePack}: lock-free {@code Set<String>} entry index eliminating {@code ZipFile.getEntry}
 *       lock contention across parallel model-loading workers</li>
 *   <li>{@code FolderResourcePack}: per-directory canonical path and case-exact file listing cache
 *       eliminating per-file {@code File.getCanonicalPath()} syscalls in {@code validatePath}</li>
 * </ul>
 */
public final class ResourcePackPatcher implements Opcodes {

    public static final String TARGET_FALLBACK_RM = "net/minecraft/client/resources/FallbackResourceManager";
    public static final String TARGET_ABSTRACT_RP = "net/minecraft/client/resources/AbstractResourcePack";
    public static final String TARGET_FILE_RP = "net/minecraft/client/resources/FileResourcePack";
    public static final String TARGET_FOLDER_RP = "net/minecraft/client/resources/FolderResourcePack";

    private static final String HELPER = "com/shiver/cleanroomturbo/runtime/resource/ResourcePackRuntimeHelper";
    private static final String FNFE = "java/io/FileNotFoundException";

    private ResourcePackPatcher() {}

    public static final class FallbackResourceManagerPatcher implements ClassPatcher {
        @Override
        public String targetInternalName() {
            return TARGET_FALLBACK_RM;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isResourcesEnabled();
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            ClassNode cn = ClassPatcher.readTree(basicClass);
            int replacements = 0;
            for (MethodNode mn : cn.methods) {
                if (isResourceLookupMethod(mn)) {
                    replacements += rewriteFileNotFoundExceptions(mn);
                }
            }
            if (replacements == 0) {
                TurboConfig.warn("FallbackResourceManager FileNotFoundException sites not found; skipping patch");
                return null;
            }
            TurboConfig.debugLog(
                    "Patched " + TARGET_FALLBACK_RM + " (" + replacements + " FileNotFoundException sites)");
            return ClassPatcher.writeFrames(loader, cn);
        }

        private static boolean isResourceLookupMethod(MethodNode mn) {
            return "func_110536_a".equals(mn.name)
                    || "getResource".equals(mn.name)
                    || "func_135056_b".equals(mn.name)
                    || "getAllResources".equals(mn.name);
        }

        private static int rewriteFileNotFoundExceptions(MethodNode mn) {
            record NewSite(TypeInsnNode newInsn, AbstractInsnNode dupInsn) {}
            Deque<NewSite> pending = new ArrayDeque<>();
            List<NewSite> toRemove = new ArrayList<>();
            List<MethodInsnNode> toRewrite = new ArrayList<>();

            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == NEW && insn instanceof TypeInsnNode tin && FNFE.equals(tin.desc)) {
                    AbstractInsnNode next = nextRealInsn(tin);
                    if (next != null && next.getOpcode() == DUP) {
                        pending.push(new NewSite(tin, next));
                    } else {
                        pending.push(new NewSite(tin, null));
                    }
                } else if (insn.getOpcode() == INVOKESPECIAL
                        && insn instanceof MethodInsnNode min
                        && FNFE.equals(min.owner)
                        && "<init>".equals(min.name)) {
                    if (!pending.isEmpty()) {
                        NewSite site = pending.pop();
                        if (site.dupInsn != null && "(Ljava/lang/String;)V".equals(min.desc)) {
                            toRemove.add(site);
                            toRewrite.add(min);
                        }
                    }
                }
            }

            for (NewSite site : toRemove) {
                mn.instructions.remove(site.newInsn);
                mn.instructions.remove(site.dupInsn);
            }
            for (MethodInsnNode initCall : toRewrite) {
                initCall.setOpcode(INVOKESTATIC);
                initCall.owner = HELPER;
                initCall.name = "missingResource";
                initCall.desc = "(Ljava/lang/String;)Ljava/io/FileNotFoundException;";
                initCall.itf = false;
            }
            return toRewrite.size();
        }
    }

    public static final class AbstractResourcePackPatcher implements ClassPatcher {
        @Override
        public String targetInternalName() {
            return TARGET_ABSTRACT_RP;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isResourcesEnabled();
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            ClassNode cn = ClassPatcher.readTree(basicClass);
            for (MethodNode mn : cn.methods) {
                if ((mn.access & ACC_STATIC) != 0
                        && ("func_110592_c".equals(mn.name) || "locationToName".equals(mn.name))
                        && mn.desc.endsWith(")Ljava/lang/String;")) {
                    if (patchLocationToName(mn)) {
                        TurboConfig.debugLog("Patched " + TARGET_ABSTRACT_RP + "." + mn.name);
                        return ClassPatcher.writeFrames(loader, cn);
                    }
                    break;
                }
            }
            TurboConfig.warn("AbstractResourcePack.locationToName mismatch; skipping patch");
            return null;
        }

        private static boolean patchLocationToName(MethodNode mn) {
            boolean hasFormatPattern = false;
            boolean hasStringFormat = false;
            List<MethodInsnNode> rlGetters = new ArrayList<>(2);
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof LdcInsnNode ldc && "%s/%s/%s".equals(ldc.cst)) {
                    hasFormatPattern = true;
                } else if (insn instanceof MethodInsnNode min) {
                    if ("java/lang/String".equals(min.owner) && "format".equals(min.name)) {
                        hasStringFormat = true;
                    } else if (min.getOpcode() == INVOKEVIRTUAL && "()Ljava/lang/String;".equals(min.desc)) {
                        rlGetters.add(min);
                    }
                }
            }
            if (!hasFormatPattern || !hasStringFormat || rlGetters.size() != 2) {
                return false;
            }

            MethodInsnNode namespaceGetter = rlGetters.get(0);
            MethodInsnNode pathGetter = rlGetters.get(1);

            mn.instructions.clear();
            mn.tryCatchBlocks.clear();
            mn.localVariables = null;

            MethodVisitor mv = mn;
            mv.visitCode();
            mv.visitVarInsn(ALOAD, 0);
            mv.visitMethodInsn(INVOKEVIRTUAL, namespaceGetter.owner, namespaceGetter.name, namespaceGetter.desc, false);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitMethodInsn(INVOKEVIRTUAL, pathGetter.owner, pathGetter.name, pathGetter.desc, false);
            mv.visitMethodInsn(
                    INVOKESTATIC,
                    HELPER,
                    "locationToName",
                    "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                    false);
            mv.visitInsn(ARETURN);
            mv.visitMaxs(2, 1);
            mv.visitEnd();
            return true;
        }
    }

    public static final class FileResourcePackPatcher implements ClassPatcher {
        private static final String FIELD_ENTRY_SET = "ct$entryNames";

        @Override
        public String targetInternalName() {
            return TARGET_FILE_RP;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isResourcesEnabled();
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            ClassNode cn = ClassPatcher.readTree(basicClass);

            addEntryIndexFieldAndHelper(cn);

            boolean patchedHas = false;
            boolean patchedInput = false;
            boolean patchedClose = false;

            for (MethodNode mn : List.copyOf(cn.methods)) {
                if (("func_110593_b".equals(mn.name) || "hasResourceName".equals(mn.name))
                        && "(Ljava/lang/String;)Z".equals(mn.desc)) {
                    patchedHas = patchHasResourceName(mn);
                } else if (("func_110591_a".equals(mn.name) || "getInputStreamByName".equals(mn.name))
                        && "(Ljava/lang/String;)Ljava/io/InputStream;".equals(mn.desc)) {
                    patchedInput = patchGetInputStreamByName(mn);
                } else if ("close".equals(mn.name) && "()V".equals(mn.desc)) {
                    patchClose(mn);
                    patchedClose = true;
                }
            }

            if (!patchedHas || !patchedClose) {
                TurboConfig.warn("FileResourcePack mismatch (has=" + patchedHas + ", input=" + patchedInput + ", close="
                        + patchedClose + "); skipping patch");
                return null;
            }

            TurboConfig.debugLog("Patched " + TARGET_FILE_RP + " (has=" + patchedHas + ", input=" + patchedInput + ")");
            return ClassPatcher.writeFrames(loader, cn);
        }

        private static void addEntryIndexFieldAndHelper(ClassNode cn) {
            if (cn.fields.stream().noneMatch(f -> FIELD_ENTRY_SET.equals(f.name))) {
                cn.fields.add(new FieldNode(
                        ACC_PRIVATE | ACC_TRANSIENT | ACC_VOLATILE, FIELD_ENTRY_SET, "Ljava/util/Set;", null, null));
            }

            if (cn.methods.stream().noneMatch(m -> "ct$getOrBuildEntries".equals(m.name))) {
                MethodVisitor mv = cn.visitMethod(
                        ACC_PRIVATE, "ct$getOrBuildEntries", "(Ljava/util/zip/ZipFile;)Ljava/util/Set;", null, null);
                mv.visitCode();
                mv.visitVarInsn(ALOAD, 0);
                mv.visitFieldInsn(GETFIELD, TARGET_FILE_RP, FIELD_ENTRY_SET, "Ljava/util/Set;");
                mv.visitVarInsn(ASTORE, 2);
                mv.visitVarInsn(ALOAD, 2);
                Label haveSet = new Label();
                mv.visitJumpInsn(IFNONNULL, haveSet);
                mv.visitVarInsn(ALOAD, 1);
                mv.visitMethodInsn(
                        INVOKESTATIC, HELPER, "buildEntrySet", "(Ljava/util/zip/ZipFile;)Ljava/util/Set;", false);
                mv.visitVarInsn(ASTORE, 2);
                mv.visitVarInsn(ALOAD, 2);
                mv.visitJumpInsn(IFNULL, haveSet);
                mv.visitVarInsn(ALOAD, 0);
                mv.visitVarInsn(ALOAD, 2);
                mv.visitFieldInsn(PUTFIELD, TARGET_FILE_RP, FIELD_ENTRY_SET, "Ljava/util/Set;");
                mv.visitLabel(haveSet);
                mv.visitVarInsn(ALOAD, 2);
                mv.visitInsn(ARETURN);
                mv.visitMaxs(2, 3);
                mv.visitEnd();
            }

            if (cn.methods.stream().noneMatch(m -> "ct$probeZipEntry".equals(m.name))) {
                MethodVisitor mv = cn.visitMethod(
                        ACC_PRIVATE,
                        "ct$probeZipEntry",
                        "(Ljava/util/zip/ZipFile;Ljava/lang/String;)Ljava/lang/Object;",
                        null,
                        null);
                mv.visitCode();
                mv.visitVarInsn(ALOAD, 0);
                mv.visitVarInsn(ALOAD, 1);
                mv.visitMethodInsn(
                        INVOKESPECIAL,
                        TARGET_FILE_RP,
                        "ct$getOrBuildEntries",
                        "(Ljava/util/zip/ZipFile;)Ljava/util/Set;",
                        false);
                mv.visitVarInsn(ALOAD, 1);
                mv.visitVarInsn(ALOAD, 2);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER,
                        "probeEntry",
                        "(Ljava/util/Set;Ljava/util/zip/ZipFile;Ljava/lang/String;)Ljava/lang/Object;",
                        false);
                mv.visitInsn(ARETURN);
                mv.visitMaxs(3, 3);
                mv.visitEnd();
            }

            if (cn.methods.stream().noneMatch(m -> "ct$getZipEntryFast".equals(m.name))) {
                MethodVisitor mv = cn.visitMethod(
                        ACC_PRIVATE,
                        "ct$getZipEntryFast",
                        "(Ljava/util/zip/ZipFile;Ljava/lang/String;)Ljava/util/zip/ZipEntry;",
                        null,
                        null);
                mv.visitCode();
                mv.visitVarInsn(ALOAD, 0);
                mv.visitVarInsn(ALOAD, 1);
                mv.visitMethodInsn(
                        INVOKESPECIAL,
                        TARGET_FILE_RP,
                        "ct$getOrBuildEntries",
                        "(Ljava/util/zip/ZipFile;)Ljava/util/Set;",
                        false);
                mv.visitVarInsn(ALOAD, 1);
                mv.visitVarInsn(ALOAD, 2);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER,
                        "getEntryFast",
                        "(Ljava/util/Set;Ljava/util/zip/ZipFile;Ljava/lang/String;)Ljava/util/zip/ZipEntry;",
                        false);
                mv.visitInsn(ARETURN);
                mv.visitMaxs(3, 3);
                mv.visitEnd();
            }
        }

        private static boolean patchHasResourceName(MethodNode mn) {
            int zfSlot = mn.maxLocals;
            int nameSlot = mn.maxLocals + 1;
            int replaced = 0;

            List<MethodInsnNode> targets = new ArrayList<>();
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode min
                        && "java/util/zip/ZipFile".equals(min.owner)
                        && "getEntry".equals(min.name)
                        && "(Ljava/lang/String;)Ljava/util/zip/ZipEntry;".equals(min.desc)) {
                    AbstractInsnNode next = nextRealInsn(min);
                    if (next != null && (next.getOpcode() == IFNULL || next.getOpcode() == IFNONNULL)) {
                        targets.add(min);
                    }
                }
            }
            if (targets.isEmpty()) {
                return false;
            }
            mn.maxLocals += 2;
            for (MethodInsnNode call : targets) {
                InsnList repl = new InsnList();
                // Stack: [ZipFile, String]
                repl.add(new VarInsnNode(ASTORE, nameSlot));
                repl.add(new VarInsnNode(ASTORE, zfSlot));
                repl.add(new VarInsnNode(ALOAD, 0));
                repl.add(new VarInsnNode(ALOAD, zfSlot));
                repl.add(new VarInsnNode(ALOAD, nameSlot));
                repl.add(new MethodInsnNode(
                        INVOKESPECIAL,
                        TARGET_FILE_RP,
                        "ct$probeZipEntry",
                        "(Ljava/util/zip/ZipFile;Ljava/lang/String;)Ljava/lang/Object;",
                        false));
                mn.instructions.insertBefore(call, repl);
                mn.instructions.remove(call);
                replaced++;
            }
            return replaced > 0;
        }

        private static boolean patchGetInputStreamByName(MethodNode mn) {
            int zfSlot = mn.maxLocals;
            int nameSlot = mn.maxLocals + 1;

            List<MethodInsnNode> targets = new ArrayList<>();
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode min
                        && "java/util/zip/ZipFile".equals(min.owner)
                        && "getEntry".equals(min.name)
                        && "(Ljava/lang/String;)Ljava/util/zip/ZipEntry;".equals(min.desc)) {
                    targets.add(min);
                }
            }
            if (targets.isEmpty()) {
                return false;
            }
            mn.maxLocals += 2;
            for (MethodInsnNode call : targets) {
                InsnList repl = new InsnList();
                repl.add(new VarInsnNode(ASTORE, nameSlot));
                repl.add(new VarInsnNode(ASTORE, zfSlot));
                repl.add(new VarInsnNode(ALOAD, 0));
                repl.add(new VarInsnNode(ALOAD, zfSlot));
                repl.add(new VarInsnNode(ALOAD, nameSlot));
                repl.add(new MethodInsnNode(
                        INVOKESPECIAL,
                        TARGET_FILE_RP,
                        "ct$getZipEntryFast",
                        "(Ljava/util/zip/ZipFile;Ljava/lang/String;)Ljava/util/zip/ZipEntry;",
                        false));
                mn.instructions.insertBefore(call, repl);
                mn.instructions.remove(call);
            }
            return true;
        }

        private static void patchClose(MethodNode mn) {
            InsnList clear = new InsnList();
            clear.add(new VarInsnNode(ALOAD, 0));
            clear.add(new InsnNode(ACONST_NULL));
            clear.add(new FieldInsnNode(PUTFIELD, TARGET_FILE_RP, FIELD_ENTRY_SET, "Ljava/util/Set;"));
            mn.instructions.insert(clear);
        }
    }

    public static final class FolderResourcePackPatcher implements ClassPatcher {
        @Override
        public String targetInternalName() {
            return TARGET_FOLDER_RP;
        }

        @Override
        public boolean isEnabled() {
            return TurboConfig.isResourcesEnabled();
        }

        @Override
        public boolean isOptional() {
            return true;
        }

        @Override
        public byte[] patch(ClassLoader loader, byte[] basicClass) {
            ClassNode cn = ClassPatcher.readTree(basicClass);
            boolean patchedValidate = false;
            boolean patchedDomains = false;

            for (MethodNode mn : cn.methods) {
                if ((mn.access & ACC_STATIC) != 0
                        && ("func_191384_a".equals(mn.name) || "validatePath".equals(mn.name))
                        && "(Ljava/io/File;Ljava/lang/String;)Z".equals(mn.desc)) {
                    if (patchValidatePath(mn)) {
                        patchedValidate = true;
                    }
                } else if ((mn.access & ACC_STATIC) == 0
                        && ("func_110587_b".equals(mn.name) || "getResourceDomains".equals(mn.name))
                        && "()Ljava/util/Set;".equals(mn.desc)) {
                    mn.instructions.insert(
                            new MethodInsnNode(INVOKESTATIC, HELPER, "clearFolderPathCache", "()V", false));
                    patchedDomains = true;
                }
            }

            if (!patchedValidate) {
                TurboConfig.warn("FolderResourcePack.validatePath mismatch; skipping patch");
                return null;
            }
            TurboConfig.debugLog("Patched " + TARGET_FOLDER_RP + " (validate=" + patchedValidate + ", domains="
                    + patchedDomains + ")");
            return ClassPatcher.writeFrames(loader, cn);
        }

        private static boolean patchValidatePath(MethodNode mn) {
            boolean hasCanonical = false;
            boolean hasEndsWith = false;
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode min) {
                    if ("java/io/File".equals(min.owner) && "getCanonicalPath".equals(min.name)) {
                        hasCanonical = true;
                    } else if ("java/lang/String".equals(min.owner) && "endsWith".equals(min.name)) {
                        hasEndsWith = true;
                    }
                }
            }
            if (!hasCanonical || !hasEndsWith) {
                return false;
            }

            mn.instructions.clear();
            mn.tryCatchBlocks.clear();
            mn.localVariables = null;

            MethodVisitor mv = mn;
            mv.visitCode();
            mv.visitVarInsn(ALOAD, 0);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitMethodInsn(
                    INVOKESTATIC, HELPER, "validateFolderPath", "(Ljava/io/File;Ljava/lang/String;)Z", false);
            mv.visitInsn(IRETURN);
            mv.visitMaxs(2, 2);
            mv.visitEnd();
            return true;
        }
    }

    private static AbstractInsnNode nextRealInsn(AbstractInsnNode insn) {
        AbstractInsnNode cur = insn.getNext();
        while (cur != null && cur.getOpcode() < 0) {
            cur = cur.getNext();
        }
        return cur;
    }
}
