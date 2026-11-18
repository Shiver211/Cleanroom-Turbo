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
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ListIterator;

/**
 * Patches {@code top.outlands.foundation.boot.ActualClassLoader} to:
 * <ul>
 *   <li>Exclude Cleanroom-Turbo's runtime package from classloading/transformation</li>
 *   <li>Use a thread-safe set for {@code invalidClasses}</li>
 *   <li>Register classpath URLs with {@code ArchiveResourceIndex}</li>
 *   <li>Override {@code findResources} and accelerate {@code getClassBytes}/{@code testGetClassBytes} (leaving {@code findResource} on {@code URLClassLoader} so StellarCore's {@code ClasspathAssetIndex} recognizes standard lookup)</li>
 *   <li>Bypass pointless parent {@code ClassNotFoundException} delegation in {@code loadClass}</li>
 *   <li>Consolidate duplicate lookups and manifest cloning in {@code findClass}</li>
 * </ul>
 */
public final class ActualClassLoaderPatcher implements ClassPatcher, Opcodes {

    public static final String TARGET = "top/outlands/foundation/boot/ActualClassLoader";
    private static final String INDEX_CLASS = "com/shiver/cleanroomturbo/runtime/ArchiveResourceIndex";
    private static final String RESOLVED_CLASS = INDEX_CLASS + "$ResolvedClassBytes";
    private static final String DEOBF_HELPER = "com/shiver/cleanroomturbo/runtime/DeobfRuntimeHelper";

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isClassloaderEnabled();
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] basicClass) {
        ClassNode cn = ClassPatcher.readTree(basicClass);
        boolean modified = false;

        boolean hasInit = false;
        boolean hasAddUrl = false;
        boolean hasGetClassBytes = false;
        boolean hasLoadClass = false;
        boolean hasFindClass = false;
        boolean hasRunTransformers = false;
        boolean hasFindResources = false;

        boolean addPkgHelper = false;
        for (MethodNode mn : java.util.List.copyOf(cn.methods)) {
            if ("<init>".equals(mn.name) && "([Ljava/net/URL;Ljava/lang/ClassLoader;)V".equals(mn.desc)) {
                hasInit = patchConstructor(mn);
                modified |= hasInit;
            } else if ("addURL".equals(mn.name) && "(Ljava/net/URL;)V".equals(mn.desc)) {
                hasAddUrl = patchAddUrl(mn);
                modified |= hasAddUrl;
            } else if ("getClassBytes".equals(mn.name) && "(Ljava/lang/String;)[B".equals(mn.desc)) {
                hasGetClassBytes = patchGetClassBytes(mn, true);
                modified |= hasGetClassBytes;
            } else if ("testGetClassBytes".equals(mn.name) && "(Ljava/lang/String;)[B".equals(mn.desc)) {
                modified |= patchGetClassBytes(mn, false);
            } else if ("loadClass".equals(mn.name) && "(Ljava/lang/String;Z)Ljava/lang/Class;".equals(mn.desc)) {
                hasLoadClass = patchLoadClass(mn);
                modified |= hasLoadClass;
            } else if ("findClass".equals(mn.name) && "(Ljava/lang/String;)Ljava/lang/Class;".equals(mn.desc)) {
                hasFindClass = patchFindClass(cn, mn);
                addPkgHelper |= hasFindClass;
                modified |= hasFindClass;
            } else if ("runTransformers".equals(mn.name)
                    && "(Ljava/lang/String;Ljava/lang/String;[B)[B".equals(mn.desc)) {
                hasRunTransformers = patchRunTransformers(mn);
                modified |= hasRunTransformers;
            } else if ("findResources".equals(mn.name) && "(Ljava/lang/String;)Ljava/util/Enumeration;".equals(mn.desc)) {
                hasFindResources = true;
            }
        }
        if (addPkgHelper) {
            addInitPackageHelperMethod(cn);
        }
        if (hasLoadClass) {
            addLoadLocalLockedMethod(cn);
        }

        if (!hasInit || !hasAddUrl || !hasGetClassBytes || !hasLoadClass || !hasFindClass || !hasRunTransformers) {
            TurboConfig.warn("ActualClassLoader signature mismatch (init=" + hasInit + ", addURL=" + hasAddUrl
                    + ", getClassBytes=" + hasGetClassBytes + ", loadClass=" + hasLoadClass
                    + ", findClass=" + hasFindClass + ", runTransformers=" + hasRunTransformers
                    + "); skipping ActualClassLoader patch");
            return null;
        }

        // Do NOT override findResource on ActualClassLoader: StellarCore ClasspathAssetIndex requires
        // getMethod("findResource", String.class).getDeclaringClass() == URLClassLoader.class.
        if (!hasFindResources) {
            addFindResources(cn);
            modified = true;
        }

        if (!modified) {
            return null;
        }
        TurboConfig.debugLog("Patched " + TARGET);
        return ClassPatcher.writeFrames(loader, cn);
    }

    private static boolean patchConstructor(MethodNode mn) {
        AbstractInsnNode targetReturn = null;
        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == RETURN) {
                targetReturn = insn;
            }
        }
        if (targetReturn == null) {
            return false;
        }

        InsnList add = new InsnList();
        // Make invalidClasses thread-safe across ForkJoinPool discovery/loading threads
        add.add(new VarInsnNode(ALOAD, 0));
        add.add(new MethodInsnNode(INVOKESTATIC, "java/util/concurrent/ConcurrentHashMap",
                "newKeySet", "()Ljava/util/concurrent/ConcurrentHashMap$KeySetView;", false));
        add.add(new FieldInsnNode(PUTFIELD, TARGET, "invalidClasses", "Ljava/util/Set;"));

        // Exclude turbo runtime classes from ActualClassLoader and transformers
        add.add(new VarInsnNode(ALOAD, 0));
        add.add(new org.objectweb.asm.tree.LdcInsnNode("com.shiver.cleanroomturbo."));
        add.add(new MethodInsnNode(INVOKEVIRTUAL, TARGET, "addClassLoaderExclusion", "(Ljava/lang/String;)V", false));

        add.add(new VarInsnNode(ALOAD, 0));
        add.add(new org.objectweb.asm.tree.LdcInsnNode("com.shiver.cleanroomturbo."));
        add.add(new MethodInsnNode(INVOKEVIRTUAL, TARGET, "addTransformerExclusion", "(Ljava/lang/String;)V", false));

        // Register initial classpath URLs
        add.add(new VarInsnNode(ALOAD, 0));
        add.add(new VarInsnNode(ALOAD, 1));
        add.add(new MethodInsnNode(INVOKESTATIC, INDEX_CLASS,
                "registerInitialUrls", "(Ljava/lang/ClassLoader;[Ljava/net/URL;)V", false));

        mn.instructions.insertBefore(targetReturn, add);
        return true;
    }

    private static boolean patchAddUrl(MethodNode mn) {
        // Insert ArchiveResourceIndex.onAddUrl(this, url) right after sources.add(url);
        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode min
                    && "java/util/List".equals(min.owner)
                    && "add".equals(min.name)) {
                AbstractInsnNode after = insn.getNext();
                if (after != null && after.getOpcode() == POP) {
                    after = after.getNext();
                }
                InsnList add = new InsnList();
                add.add(new VarInsnNode(ALOAD, 0));
                add.add(new VarInsnNode(ALOAD, 1));
                add.add(new MethodInsnNode(INVOKESTATIC, INDEX_CLASS,
                        "onAddUrl", "(Ljava/lang/ClassLoader;Ljava/net/URL;)V", false));
                mn.instructions.insertBefore(after, add);
                return true;
            }
        }
        return false;
    }

    private static boolean patchGetClassBytes(MethodNode mn, boolean recordNegative) {
        InsnList prefix = new InsnList();
        LabelNode fallback = new LabelNode();

        // byte[] fast = ArchiveResourceIndex.getClassBytesFromIndex(this, name, this.resourceCache, negCache);
        prefix.add(new VarInsnNode(ALOAD, 0));
        prefix.add(new VarInsnNode(ALOAD, 1));
        prefix.add(new VarInsnNode(ALOAD, 0));
        prefix.add(new FieldInsnNode(GETFIELD, TARGET, "resourceCache", "Ljava/util/Map;"));
        if (recordNegative) {
            prefix.add(new VarInsnNode(ALOAD, 0));
            prefix.add(new FieldInsnNode(GETFIELD, TARGET, "negativeResourceCache", "Ljava/util/Set;"));
        } else {
            prefix.add(new InsnNode(ACONST_NULL));
        }
        prefix.add(new MethodInsnNode(INVOKESTATIC, INDEX_CLASS,
                "getClassBytesFromIndex",
                "(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/util/Map;Ljava/util/Set;)[B", false));
        prefix.add(new InsnNode(DUP));
        LabelNode notFound = new LabelNode();
        prefix.add(new JumpInsnNode(IFNULL, notFound));
        prefix.add(new InsnNode(ARETURN));

        prefix.add(notFound);
        prefix.add(new InsnNode(POP));

        // If negative cache already recorded miss or there are no fallback URLs, return null immediately
        if (recordNegative) {
            prefix.add(new VarInsnNode(ALOAD, 0));
            prefix.add(new FieldInsnNode(GETFIELD, TARGET, "negativeResourceCache", "Ljava/util/Set;"));
            prefix.add(new VarInsnNode(ALOAD, 1));
            prefix.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/Set", "contains", "(Ljava/lang/Object;)Z", true));
            prefix.add(new JumpInsnNode(IFEQ, fallback));
            prefix.add(new InsnNode(ACONST_NULL));
            prefix.add(new InsnNode(ARETURN));
        } else {
            prefix.add(new VarInsnNode(ALOAD, 0));
            prefix.add(new MethodInsnNode(INVOKESTATIC, INDEX_CLASS,
                    "forLoader", "(Ljava/lang/ClassLoader;)L" + INDEX_CLASS + ";", false));
            prefix.add(new InsnNode(DUP));
            LabelNode hasIdx = new LabelNode();
            prefix.add(new JumpInsnNode(IFNONNULL, hasIdx));
            prefix.add(new InsnNode(POP));
            prefix.add(new JumpInsnNode(GOTO, fallback));
            prefix.add(hasIdx);
            prefix.add(new MethodInsnNode(INVOKEVIRTUAL, INDEX_CLASS, "hasFallbackUrls", "()Z", false));
            prefix.add(new JumpInsnNode(IFNE, fallback));
            prefix.add(new InsnNode(ACONST_NULL));
            prefix.add(new InsnNode(ARETURN));
        }

        prefix.add(fallback);
        mn.instructions.insert(prefix);
        return true;
    }

    private static boolean patchLoadClass(MethodNode mn) {
        // Rewrite loadClass cleanly while preserving exact delegation semantics
        mn.instructions.clear();
        mn.tryCatchBlocks.clear();
        mn.localVariables = null;

        MethodVisitor mv = mn;
        mv.visitCode();

        // Class<?> c = findLoadedClass(name);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKEVIRTUAL, TARGET, "findLoadedClass", "(Ljava/lang/String;)Ljava/lang/Class;", false);
        mv.visitVarInsn(ASTORE, 3);
        mv.visitVarInsn(ALOAD, 3);
        Label notLoaded = new Label();
        mv.visitJumpInsn(IFNULL, notLoaded);
        mv.visitVarInsn(ILOAD, 2);
        Label retLoaded = new Label();
        mv.visitJumpInsn(IFEQ, retLoaded);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 3);
        mv.visitMethodInsn(INVOKEVIRTUAL, TARGET, "resolveClass", "(Ljava/lang/Class;)V", false);
        mv.visitLabel(retLoaded);
        mv.visitVarInsn(ALOAD, 3);
        mv.visitInsn(ARETURN);

        // TrieNode inc = classLoaderInclusions.getFirstKeyValueNode(name);
        mv.visitLabel(notLoaded);
        mv.visitFieldInsn(GETSTATIC, TARGET, "classLoaderInclusions", "Ltop/outlands/foundation/trie/PrefixTrie;");
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKEVIRTUAL, "top/outlands/foundation/trie/PrefixTrie",
                "getFirstKeyValueNode", "(Ljava/lang/String;)Ltop/outlands/foundation/trie/TrieNode;", false);
        mv.visitVarInsn(ASTORE, 4);
        mv.visitVarInsn(ALOAD, 4);
        Label notIncluded = new Label();
        mv.visitJumpInsn(IFNULL, notIncluded);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKEVIRTUAL, "top/outlands/foundation/trie/TrieNode", "getValue", "()Ljava/lang/Object;", false);
        mv.visitTypeInsn(CHECKCAST, "java/lang/Boolean");
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false);
        mv.visitJumpInsn(IFEQ, notIncluded);

        Label findDirect = new Label();
        mv.visitLabel(findDirect);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKESPECIAL, TARGET, "ct$loadLocalLocked", "(Ljava/lang/String;)Ljava/lang/Class;", false);
        mv.visitVarInsn(ASTORE, 5);
        mv.visitVarInsn(ILOAD, 2);
        Label retFound = new Label();
        mv.visitJumpInsn(IFEQ, retFound);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 5);
        mv.visitMethodInsn(INVOKEVIRTUAL, TARGET, "resolveClass", "(Ljava/lang/Class;)V", false);
        mv.visitLabel(retFound);
        mv.visitVarInsn(ALOAD, 5);
        mv.visitInsn(ARETURN);

        // Check exclusion & ArchiveResourceIndex.shouldBypassParent(this, name)
        mv.visitLabel(notIncluded);
        mv.visitFieldInsn(GETSTATIC, TARGET, "classLoaderExceptions", "Ltop/outlands/foundation/trie/PrefixTrie;");
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKEVIRTUAL, "top/outlands/foundation/trie/PrefixTrie",
                "getFirstKeyValueNode", "(Ljava/lang/String;)Ltop/outlands/foundation/trie/TrieNode;", false);
        mv.visitVarInsn(ASTORE, 5);
        mv.visitVarInsn(ALOAD, 5);
        Label checkBypass = new Label();
        mv.visitJumpInsn(IFNULL, checkBypass);
        mv.visitVarInsn(ALOAD, 5);
        mv.visitMethodInsn(INVOKEVIRTUAL, "top/outlands/foundation/trie/TrieNode", "getValue", "()Ljava/lang/Object;", false);
        mv.visitTypeInsn(CHECKCAST, "java/lang/Boolean");
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false);
        Label delegateParent = new Label();
        mv.visitJumpInsn(IFNE, delegateParent);

        mv.visitLabel(checkBypass);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKESTATIC, INDEX_CLASS, "shouldBypassParent",
                "(Ljava/lang/ClassLoader;Ljava/lang/String;)Z", false);
        mv.visitJumpInsn(IFNE, findDirect);

        mv.visitLabel(delegateParent);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitVarInsn(ILOAD, 2);
        mv.visitMethodInsn(INVOKESPECIAL, "java/net/URLClassLoader", "loadClass", "(Ljava/lang/String;Z)Ljava/lang/Class;", false);
        mv.visitInsn(ARETURN);

        mv.visitMaxs(3, 6);
        mv.visitEnd();
        return true;
    }

    /**
     * Records the pre-transformer raw class bytes around {@code runTransformers} so
     * {@code DeobfuscationTransformer} can detect classes already modified by upstream coremods
     * (some of which emit stale {@code max_stack} and rely on {@code ClassWriter.COMPUTE_MAXS}).
     */
    private static boolean patchRunTransformers(MethodNode mn) {
        mn.instructions.clear();
        mn.tryCatchBlocks.clear();
        mn.localVariables = null;

        MethodVisitor mv = mn;
        mv.visitCode();

        Label tryStart = new Label();
        Label tryEnd = new Label();
        Label catchStart = new Label();
        mv.visitTryCatchBlock(tryStart, tryEnd, catchStart, null);

        mv.visitVarInsn(ALOAD, 3);
        mv.visitMethodInsn(INVOKESTATIC, DEOBF_HELPER, "enterTransform", "([B)[B", false);
        mv.visitVarInsn(ASTORE, 4);

        mv.visitLabel(tryStart);
        mv.visitFieldInsn(GETSTATIC, TARGET, "transformerHolder", "Ltop/outlands/foundation/boot/TransformerHolder;");
        mv.visitFieldInsn(GETFIELD, "top/outlands/foundation/boot/TransformerHolder", "runTransformersFunction",
                "Ltop/outlands/foundation/function/TransformerFunction;");
        mv.visitVarInsn(ALOAD, 1);
        mv.visitVarInsn(ALOAD, 2);
        mv.visitVarInsn(ALOAD, 3);
        mv.visitMethodInsn(INVOKEINTERFACE, "top/outlands/foundation/function/TransformerFunction", "apply",
                "(Ljava/lang/String;Ljava/lang/String;[B)[B", true);
        mv.visitVarInsn(ASTORE, 5);
        mv.visitLabel(tryEnd);

        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKESTATIC, DEOBF_HELPER, "exitTransform", "([B)V", false);
        mv.visitVarInsn(ALOAD, 5);
        mv.visitInsn(ARETURN);

        mv.visitLabel(catchStart);
        mv.visitVarInsn(ASTORE, 5);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKESTATIC, DEOBF_HELPER, "exitTransform", "([B)V", false);
        mv.visitVarInsn(ALOAD, 5);
        mv.visitInsn(ATHROW);

        mv.visitMaxs(4, 6);
        mv.visitEnd();
        return true;
    }

    /**
     * Patches the resource & manifest lookup portion of {@code findClass} (lines ~212-235 in Foundation 0.19.11):
     * resolves bytes, CodeSource URL, cached Manifest and sealing status in one indexed lookup,
     * falling back to original {@code findCodeSourceConnectionFor} ONLY when non-JAR fallback URLs exist.
     */
    private static boolean patchFindClass(ClassNode cn, MethodNode mn) {
        MethodInsnNode findCodeSourceCall = null;
        MethodInsnNode getFirstTransformerExceptionCall = null;

        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode min && TARGET.equals(min.owner)) {
                if ("findCodeSourceConnectionFor".equals(min.name)) {
                    findCodeSourceCall = min;
                }
            } else if (insn instanceof FieldInsnNode fin
                    && TARGET.equals(fin.owner)
                    && "transformerExceptions".equals(fin.name)
                    && fin.getOpcode() == GETSTATIC) {
                getFirstTransformerExceptionCall = null;
                // Record exact insertion anchor before transformerExceptions check
                AbstractInsnNode check = fin;
                // Walk backwards slightly to find the start of the line (`GETSTATIC transformerExceptions`)
                if (findCodeSourceCall != null) {
                    getFirstTransformerExceptionCall = new MethodInsnNode(NOP, "", "", "", false); // marker unused
                    // Break on first transformerExceptions after findCodeSourceCall
                    return patchFindClassSegment(cn, mn, findCodeSourceCall, fin);
                }
            }
        }
        return false;
    }

    private static boolean patchFindClassSegment(ClassNode cn, MethodNode mn,
                                                 MethodInsnNode findCodeSourceCall, FieldInsnNode transformerExceptionsGet) {
        // Locate ASTORE 9 (urlConnection) right after findCodeSourceConnectionFor
        AbstractInsnNode afterFindCodeSource = findCodeSourceCall.getNext();
        if (!(afterFindCodeSource instanceof VarInsnNode v9) || v9.getOpcode() != ASTORE || v9.var != 9) {
            return false;
        }
        // Check var 8 = fileName, var 5 = untransformedName, var 6 = lastDot, var 7 = packageName, var 10 = signers
        // Also find local variable start: look right BEFORE `ALOAD 0; ALOAD 8; invoke findCodeSourceConnectionFor`
        AbstractInsnNode beforeFindConn = findCodeSourceCall.getPrevious(); // ALOAD 8
        if (!(beforeFindConn instanceof VarInsnNode) || ((VarInsnNode) beforeFindConn).var != 8) {
            return false;
        }
        AbstractInsnNode startNode = beforeFindConn.getPrevious(); // ALOAD 0
        if (!(startNode instanceof VarInsnNode) || ((VarInsnNode) startNode).var != 0) {
            return false;
        }

        // We keep the fallback segment untouched OR replace the body [startNode .. transformerExceptionsGet) cleanly:
        // Wait: notice lines after `transformerExceptions` ALSO read `urlConnection` (var 9) and `signers` (var 10)
        // ONLY to construct `new CodeSource(urlConnection == null ? null : urlConnection.getURL(), signers)` AND call `getClassBytes(untransformedName)`!
        // Look how clean it is to replace [startNode .. transformerExceptionsGet) with:
        // 1) Try `ResolvedClassBytes res = ArchiveResourceIndex.resolveForFindClass(...)`
        // 2) If `res != null`: handle definePackage / sealed warnings using cached Manifest + define `URL resUrl = res.codeSourceUrl`, `signers = res.signers`!
        // 3) If `res == null`: check `hasFallbackUrls()` -> ONLY if true execute original `startNode..transformerExceptionsGet`!
        // AND replace `urlConnection == null ? null : new CodeSource(urlConnection.getURL(), signers)` OR synthesize URL via a small helper or wrap `urlConnection`?
        // WAIT: Even cleaner! Look at what lines AFTER `transformerExceptionsGet` use `urlConnection` (var 9) for:
        // ONLY `urlConnection == null ? null : new CodeSource(urlConnection.getURL(), signers)`!
        // If we replace `findCodeSourceConnectionFor` result OR have `ct$syntheticConnection(URL)`? No, calling `resUrl` or storing a synthetic URLConnection subclass is overkill when we can simply rewrite `getClassBytes` + `urlConnection`!
        // WAIT: What if `ct$urlConnection(URL codeSourceUrl)` OR replacing the two `urlConnection.getURL()` usages with `ct$codeSourceUrl`?
        // Actually look at the helper method approach: inject a small helper method `ct$prepareClassSource(String fileName, String untransformedName, String packageName, int lastDot, ResolvedClassBytes[] holder)` -> NO, even simpler:
        // Leave original `startNode..transformerExceptionsGet` INTACT as the `fallback:` branch!
        // Before `startNode`, check:
        //   ResolvedClassBytes res = ArchiveResourceIndex.resolveForFindClass(this, fileName, untransformedName, needMeta, this.resourceCache);
        //   if (res != null) {
        //       handlePackage(res, packageName, lastDot, untransformedName); // calls definePackage / warn only if needed
        //       signers = res.signers;
        //       urlConnection = new CachedUrlConnection(res.codeSourceUrl); // lightweight 2-field stub whose getURL() returns res.codeSourceUrl with ZERO IO!!
        //       goto afterPackageHandling; // jump directly to transformerExceptionsGet!
        //   }
        //   if (!ArchiveResourceIndex.forLoader(this).hasFallbackUrls()) {
        //       signers = null;
        //       urlConnection = null;
        //       goto afterPackageHandling;
        //   }
        //   // else run original vanilla fallback (findCodeSourceConnectionFor + URLJarFile)!

        // Inject helper method on ActualClassLoader to handle package sealing checks cleanly in Java?
        // Wait: ActualClassLoader calls `definePackage` (protected on ClassLoader) and `getDefinedPackage` (protected) and `isSealed` (protected).
        // Let's write a small package/reflection-free method right inside ActualClassLoader OR let `definePackage` / `getDefinedPackage` / `isSealed` run via small ASM helper!
        // Writing a tiny bytecode method `ct$initPackageFromResolved(Ljava/lang/String;ILtop/outlands/...;L...ResolvedClassBytes;)V`? Even simpler: right inside `findClass` bytecode!

        // Check `CachedUrlConnection`: a 10-line static class in `com.shiver.cleanroomturbo.runtime.ArchiveResourceIndex$StubURLConnection extends java.net.URLConnection`
        // whose `getURL()` returns `this.url` and `connect()` is empty! Cost = 1 tiny 16-byte object per loaded class, or ONLY created for CodeSource (and ZERO Zip/URL/Manifest IO)!
        // Inject helper method on ActualClassLoader (added after method iteration completes)
        LabelNode fallbackLabel = new LabelNode();
        LabelNode afterPackageLabel = new LabelNode();

        InsnList fastPath = new InsnList();
        // ResolvedClassBytes res = ArchiveResourceIndex.resolveForFindClass(this, fileName, untransformedName, lastDot > -1 && !untransformedName.startsWith("net.minecraft."), resourceCache);
        fastPath.add(new VarInsnNode(ALOAD, 0));
        fastPath.add(new VarInsnNode(ALOAD, 8)); // fileName
        fastPath.add(new VarInsnNode(ALOAD, 5)); // untransformedName
        fastPath.add(new VarInsnNode(ILOAD, 6)); // lastDot
        LabelNode needMetaFalse = new LabelNode();
        LabelNode afterNeedMeta = new LabelNode();
        fastPath.add(new JumpInsnNode(IFLE, needMetaFalse));
        fastPath.add(new VarInsnNode(ALOAD, 5));
        fastPath.add(new org.objectweb.asm.tree.LdcInsnNode("net.minecraft."));
        fastPath.add(new MethodInsnNode(INVOKEVIRTUAL, "java/lang/String", "startsWith", "(Ljava/lang/String;)Z", false));
        fastPath.add(new JumpInsnNode(IFNE, needMetaFalse));
        fastPath.add(new InsnNode(ICONST_1));
        fastPath.add(new JumpInsnNode(GOTO, afterNeedMeta));
        fastPath.add(needMetaFalse);
        fastPath.add(new InsnNode(ICONST_0));
        fastPath.add(afterNeedMeta);
        fastPath.add(new VarInsnNode(ALOAD, 0));
        fastPath.add(new FieldInsnNode(GETFIELD, TARGET, "resourceCache", "Ljava/util/Map;"));
        fastPath.add(new MethodInsnNode(INVOKESTATIC, INDEX_CLASS, "resolveForFindClass",
                "(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/String;ZLjava/util/Map;)L" + RESOLVED_CLASS + ";", false));
        fastPath.add(new InsnNode(DUP));
        LabelNode resMiss = new LabelNode();
        fastPath.add(new JumpInsnNode(IFNULL, resMiss));

        // Cache resolved into var? Better: consume via helper + StubURLConnection cleanly using stack/temp via helper!
        // Call this.ct$applyResolvedMetadata(lastDot, untransformedName, packageName, res) -> returns URLConnection stub
        fastPath.add(new InsnNode(DUP)); // res, res
        fastPath.add(new FieldInsnNode(GETFIELD, RESOLVED_CLASS, "signers", "[Ljava/security/CodeSigner;"));
        fastPath.add(new VarInsnNode(ASTORE, 10)); // signers = res.signers; stack: [res]

        fastPath.add(new VarInsnNode(ALOAD, 0)); // stack: [res, this]
        fastPath.add(new InsnNode(SWAP));        // stack: [this, res]
        fastPath.add(new VarInsnNode(ILOAD, 6)); // lastDot
        fastPath.add(new VarInsnNode(ALOAD, 5)); // untransformedName
        fastPath.add(new VarInsnNode(ALOAD, 7)); // packageName
        fastPath.add(new MethodInsnNode(INVOKESPECIAL, TARGET, "ct$applyResolvedMetadata",
                "(L" + RESOLVED_CLASS + ";ILjava/lang/String;Ljava/lang/String;)Ljava/net/URLConnection;", false));
        fastPath.add(new VarInsnNode(ASTORE, 9)); // urlConnection
        fastPath.add(new JumpInsnNode(GOTO, afterPackageLabel));

        fastPath.add(resMiss);
        fastPath.add(new InsnNode(POP));
        // If no fallback URLs exist, skip findCodeSourceConnectionFor completely
        fastPath.add(new VarInsnNode(ALOAD, 0));
        fastPath.add(new MethodInsnNode(INVOKESTATIC, INDEX_CLASS, "forLoader", "(Ljava/lang/ClassLoader;)L" + INDEX_CLASS + ";", false));
        fastPath.add(new InsnNode(DUP));
        LabelNode hasIndexForFallback = new LabelNode();
        fastPath.add(new JumpInsnNode(IFNONNULL, hasIndexForFallback));
        fastPath.add(new InsnNode(POP));
        fastPath.add(new JumpInsnNode(GOTO, fallbackLabel));
        fastPath.add(hasIndexForFallback);
        fastPath.add(new MethodInsnNode(INVOKEVIRTUAL, INDEX_CLASS, "hasFallbackUrls", "()Z", false));
        fastPath.add(new JumpInsnNode(IFNE, fallbackLabel));

        // Definite miss across all JARs (synthetic or ClassNotFoundException)
        fastPath.add(new InsnNode(ACONST_NULL));
        fastPath.add(new VarInsnNode(ASTORE, 9));
        fastPath.add(new InsnNode(ACONST_NULL));
        fastPath.add(new VarInsnNode(ASTORE, 10));
        fastPath.add(new JumpInsnNode(GOTO, afterPackageLabel));
        fastPath.add(fallbackLabel);

        mn.instructions.insertBefore(startNode, fastPath);
        mn.instructions.insertBefore(transformerExceptionsGet, afterPackageLabel);
        hookFindClassThrowableCatch(mn);
        return true;
    }

    private static void hookFindClassThrowableCatch(MethodNode mn) {
        for (TryCatchBlockNode tcb : mn.tryCatchBlocks) {
            if ("java/lang/Throwable".equals(tcb.type) && tcb.handler != null) {
                AbstractInsnNode insn = tcb.handler.getNext();
                while (insn != null && insn.getOpcode() < 0) {
                    insn = insn.getNext();
                }
                if (insn instanceof VarInsnNode vStore && vStore.getOpcode() == ASTORE) {
                    InsnList logHook = new InsnList();
                    logHook.add(new VarInsnNode(ALOAD, 0));
                    logHook.add(new VarInsnNode(ALOAD, 1));
                    logHook.add(new VarInsnNode(ALOAD, vStore.var));
                    logHook.add(new MethodInsnNode(INVOKESTATIC, INDEX_CLASS, "onFindClassThrowable",
                            "(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Throwable;)V", false));
                    mn.instructions.insert(vStore, logHook);
                    return;
                }
            }
        }
    }

    private static void addLoadLocalLockedMethod(ClassNode cn) {
        for (MethodNode m : cn.methods) {
            if ("ct$loadLocalLocked".equals(m.name)) {
                return;
            }
        }
        MethodVisitor mv = cn.visitMethod(ACC_PRIVATE, "ct$loadLocalLocked",
                "(Ljava/lang/String;)Ljava/lang/Class;", "(Ljava/lang/String;)Ljava/lang/Class<*>;",
                new String[]{"java/lang/ClassNotFoundException"});
        mv.visitCode();
        Label tryStart = new Label();
        Label tryEnd = new Label();
        Label catchHandler = new Label();
        Label catchEnd = new Label();

        mv.visitTryCatchBlock(tryStart, tryEnd, catchHandler, null);
        mv.visitTryCatchBlock(catchHandler, catchEnd, catchHandler, null);

        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKEVIRTUAL, TARGET, "getClassLoadingLock", "(Ljava/lang/String;)Ljava/lang/Object;", false);
        mv.visitInsn(DUP);
        mv.visitVarInsn(ASTORE, 2);
        mv.visitInsn(MONITORENTER);

        mv.visitLabel(tryStart);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKEVIRTUAL, TARGET, "findLoadedClass", "(Ljava/lang/String;)Ljava/lang/Class;", false);
        mv.visitVarInsn(ASTORE, 3);
        mv.visitVarInsn(ALOAD, 3);
        Label alreadyLoaded = new Label();
        mv.visitJumpInsn(IFNONNULL, alreadyLoaded);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKEVIRTUAL, TARGET, "findClass", "(Ljava/lang/String;)Ljava/lang/Class;", false);
        mv.visitVarInsn(ASTORE, 3);

        mv.visitLabel(alreadyLoaded);
        mv.visitVarInsn(ALOAD, 2);
        mv.visitInsn(MONITOREXIT);
        mv.visitLabel(tryEnd);
        mv.visitVarInsn(ALOAD, 3);
        mv.visitInsn(ARETURN);

        mv.visitLabel(catchHandler);
        mv.visitVarInsn(ASTORE, 4);
        mv.visitVarInsn(ALOAD, 2);
        mv.visitInsn(MONITOREXIT);
        mv.visitLabel(catchEnd);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitInsn(ATHROW);

        mv.visitMaxs(2, 5);
        mv.visitEnd();
    }

    private static void addInitPackageHelperMethod(ClassNode cn) {
        for (MethodNode m : cn.methods) {
            if ("ct$applyResolvedMetadata".equals(m.name)) {
                return;
            }
        }
        MethodVisitor mv = cn.visitMethod(ACC_PRIVATE, "ct$applyResolvedMetadata",
                "(L" + RESOLVED_CLASS + ";ILjava/lang/String;Ljava/lang/String;)Ljava/net/URLConnection;", null, null);
        mv.visitCode();

        // if (lastDot > -1 && !untransformedName.startsWith("net.minecraft.") && res.manifest != null)
        Label afterPkg = new Label();
        mv.visitVarInsn(ILOAD, 2);
        mv.visitInsn(ICONST_M1);
        mv.visitJumpInsn(IF_ICMPLE, afterPkg);
        mv.visitVarInsn(ALOAD, 3);
        mv.visitLdcInsn("net.minecraft.");
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "startsWith", "(Ljava/lang/String;)Z", false);
        mv.visitJumpInsn(IFNE, afterPkg);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitFieldInsn(GETFIELD, RESOLVED_CLASS, "manifest", "Ljava/util/jar/Manifest;");
        mv.visitInsn(DUP);
        mv.visitVarInsn(ASTORE, 5);
        mv.visitJumpInsn(IFNULL, afterPkg);

        // Package pkg = getDefinedPackage(packageName);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKEVIRTUAL, TARGET, "getDefinedPackage", "(Ljava/lang/String;)Ljava/lang/Package;", false);
        mv.visitVarInsn(ASTORE, 6);
        mv.visitVarInsn(ALOAD, 6);
        Label pkgExists = new Label();
        mv.visitJumpInsn(IFNONNULL, pkgExists);

        // definePackage(packageName, manifest, res.jarFileUrl); guard concurrent package creation
        Label pkgTryStart = new Label();
        Label pkgTryEnd = new Label();
        Label pkgCatch = new Label();
        mv.visitTryCatchBlock(pkgTryStart, pkgTryEnd, pkgCatch, "java/lang/IllegalArgumentException");
        mv.visitLabel(pkgTryStart);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitVarInsn(ALOAD, 5);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitFieldInsn(GETFIELD, RESOLVED_CLASS, "jarFileUrl", "Ljava/net/URL;");
        mv.visitMethodInsn(INVOKEVIRTUAL, TARGET, "definePackage",
                "(Ljava/lang/String;Ljava/util/jar/Manifest;Ljava/net/URL;)Ljava/lang/Package;", false);
        mv.visitInsn(POP);
        mv.visitLabel(pkgTryEnd);
        mv.visitJumpInsn(GOTO, afterPkg);

        mv.visitLabel(pkgCatch);
        mv.visitVarInsn(ASTORE, 7);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKEVIRTUAL, TARGET, "getDefinedPackage", "(Ljava/lang/String;)Ljava/lang/Package;", false);
        mv.visitJumpInsn(IFNONNULL, afterPkg);
        mv.visitVarInsn(ALOAD, 7);
        mv.visitInsn(ATHROW);

        // pkg != null: only check sealing if pkg.isSealed() || res.jarHasSealed
        mv.visitLabel(pkgExists);
        mv.visitVarInsn(ALOAD, 6);
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Package", "isSealed", "()Z", false);
        Label checkSealing = new Label();
        mv.visitJumpInsn(IFNE, checkSealing);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitFieldInsn(GETFIELD, RESOLVED_CLASS, "jarHasSealed", "Z");
        mv.visitJumpInsn(IFEQ, afterPkg);

        mv.visitLabel(checkSealing);
        mv.visitVarInsn(ALOAD, 6);
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Package", "isSealed", "()Z", false);
        Label checkJarSeal = new Label();
        mv.visitJumpInsn(IFEQ, checkJarSeal);
        mv.visitVarInsn(ALOAD, 6);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitFieldInsn(GETFIELD, RESOLVED_CLASS, "jarFileUrl", "Ljava/net/URL;");
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Package", "isSealed", "(Ljava/net/URL;)Z", false);
        mv.visitJumpInsn(IFNE, checkJarSeal);
        mv.visitFieldInsn(GETSTATIC, "top/outlands/foundation/boot/Foundation", "LOGGER", "Lorg/apache/logging/log4j/Logger;");
        mv.visitLdcInsn("The jar file {} is trying to seal already secured path {}");
        mv.visitVarInsn(ALOAD, 1);
        mv.visitFieldInsn(GETFIELD, RESOLVED_CLASS, "jarName", "Ljava/lang/String;");
        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKEINTERFACE, "org/apache/logging/log4j/Logger", "warn",
                "(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V", true);
        mv.visitJumpInsn(GOTO, afterPkg);

        mv.visitLabel(checkJarSeal);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitFieldInsn(GETFIELD, RESOLVED_CLASS, "jarHasSealed", "Z");
        mv.visitJumpInsn(IFEQ, afterPkg);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitVarInsn(ALOAD, 5);
        mv.visitMethodInsn(INVOKEVIRTUAL, TARGET, "isSealed", "(Ljava/lang/String;Ljava/util/jar/Manifest;)Z", false);
        mv.visitJumpInsn(IFEQ, afterPkg);
        mv.visitFieldInsn(GETSTATIC, "top/outlands/foundation/boot/Foundation", "LOGGER", "Lorg/apache/logging/log4j/Logger;");
        mv.visitLdcInsn("The jar file {} has a security seal for path {}, but that path is defined and not secure");
        mv.visitVarInsn(ALOAD, 1);
        mv.visitFieldInsn(GETFIELD, RESOLVED_CLASS, "jarName", "Ljava/lang/String;");
        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKEINTERFACE, "org/apache/logging/log4j/Logger", "warn",
                "(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V", true);

        mv.visitLabel(afterPkg);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKESTATIC, INDEX_CLASS, "wrapUrlConnection",
                "(L" + RESOLVED_CLASS + ";)Ljava/net/URLConnection;", false);
        mv.visitInsn(ARETURN);

        mv.visitMaxs(4, 8);
        mv.visitEnd();
    }

    private static void addFindResources(ClassNode cn) {
        MethodVisitor mv = cn.visitMethod(ACC_PUBLIC, "findResources",
                "(Ljava/lang/String;)Ljava/util/Enumeration;",
                "(Ljava/lang/String;)Ljava/util/Enumeration<Ljava/net/URL;>;",
                new String[]{"java/io/IOException"});
        mv.visitCode();
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKESTATIC, INDEX_CLASS, "findResourcesList",
                "(Ljava/lang/ClassLoader;Ljava/lang/String;)Ljava/util/List;", false);
        mv.visitVarInsn(ASTORE, 2);

        mv.visitVarInsn(ALOAD, 0);
        mv.visitMethodInsn(INVOKESTATIC, INDEX_CLASS, "forLoader",
                "(Ljava/lang/ClassLoader;)L" + INDEX_CLASS + ";", false);
        mv.visitInsn(DUP);
        Label fastEnum = new Label();
        mv.visitJumpInsn(IFNULL, fastEnum);
        mv.visitMethodInsn(INVOKEVIRTUAL, INDEX_CLASS, "hasFallbackUrls", "()Z", false);
        Label fallbackLoop = new Label();
        mv.visitJumpInsn(IFNE, fallbackLoop);

        mv.visitVarInsn(ALOAD, 2);
        mv.visitMethodInsn(INVOKESTATIC, "java/util/Collections", "enumeration",
                "(Ljava/util/Collection;)Ljava/util/Enumeration;", false);
        mv.visitInsn(ARETURN);

        mv.visitLabel(fastEnum);
        mv.visitInsn(POP);
        mv.visitLabel(fallbackLoop);
        mv.visitTypeInsn(NEW, "java/util/ArrayList");
        mv.visitInsn(DUP);
        mv.visitVarInsn(ALOAD, 2);
        mv.visitMethodInsn(INVOKESPECIAL, "java/util/ArrayList", "<init>", "(Ljava/util/Collection;)V", false);
        mv.visitVarInsn(ASTORE, 3);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKESPECIAL, "java/net/URLClassLoader", "findResources",
                "(Ljava/lang/String;)Ljava/util/Enumeration;", false);
        mv.visitVarInsn(ASTORE, 4);
        Label loop = new Label();
        Label done = new Label();
        mv.visitLabel(loop);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Enumeration", "hasMoreElements", "()Z", true);
        mv.visitJumpInsn(IFEQ, done);
        mv.visitVarInsn(ALOAD, 3);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Enumeration", "nextElement", "()Ljava/lang/Object;", true);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z", true);
        mv.visitInsn(POP);
        mv.visitJumpInsn(GOTO, loop);
        mv.visitLabel(done);
        mv.visitVarInsn(ALOAD, 3);
        mv.visitMethodInsn(INVOKESTATIC, "java/util/Collections", "enumeration",
                "(Ljava/util/Collection;)Ljava/util/Enumeration;", false);
        mv.visitInsn(ARETURN);
        mv.visitMaxs(3, 5);
        mv.visitEnd();
    }
}
