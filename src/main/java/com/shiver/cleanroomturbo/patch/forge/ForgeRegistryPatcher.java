package com.shiver.cleanroomturbo.patch.forge;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.patch.ClassPatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Patches {@code net.minecraftforge.registries.ForgeRegistry} to:
 * <ul>
 *   <li>Cache a flat values array snapshot for {@code iterator()}, eliminating per-element
 *       {@code BitSet.nextSetBit} + boxed {@code Integer} + Guava {@code HashBiMap.get} lookups</li>
 *   <li>Serve frozen {@code getID(V)}, {@code getIDRaw(V)}, {@code getValue(int)}, and {@code getRaw(int)}
 *       queries from a zero-boxing dense array + open-addressed hash table</li>
 *   <li>Hoist {@code Loader.activeModContainer()} out of the {@code sync(...)} loop so
 *       {@code ForgeRegistry.sync} does not trigger tens of thousands of {@code StackWalker.walk} calls</li>
 *   <li>Automatically invalidate caches across every vanilla and Mixin-woven method (such as GroovyScript's
 *       {@code groovyScript$putDummy} / {@code groovyScript$forceAdd} / {@code groovyScript$removeDummy} /
 *       {@code groovyScript$removeEntry} / {@code groovyScript$onReload}) that mutates {@code ids},
 *       {@code availabilityMap}, {@code defaultValue}, or {@code isFrozen}</li>
 * </ul>
 */
public final class ForgeRegistryPatcher implements ClassPatcher, Opcodes {

    public static final String TARGET = "net/minecraftforge/registries/ForgeRegistry";
    private static final String ENTRY_INTERNAL = "net/minecraftforge/registries/IForgeRegistryEntry";
    private static final String ENTRY_DESC = "L" + ENTRY_INTERNAL + ";";
    private static final String HELPER = "com/shiver/cleanroomturbo/runtime/forge/ForgeRegistryRuntimeHelper";
    private static final String SNAPSHOT = HELPER + "$Snapshot";
    private static final String SNAPSHOT_DESC = "L" + SNAPSHOT + ";";

    private static final String FIELD_ITER_CACHE = "ct$iterCache";
    private static final String FIELD_FROZEN_SNAP = "ct$frozenSnapshot";

    private static final Set<String> MAP_OWNERS = Set.of(
            "com/google/common/collect/BiMap",
            "com/google/common/collect/HashBiMap",
            "com/google/common/collect/AbstractBiMap",
            "java/util/Map",
            "java/util/Map$Entry",
            "java/util/AbstractMap",
            "java/util/HashMap",
            "java/util/Set",
            "java/util/Collection",
            "java/util/Iterator");

    private static final Set<String> MAP_MUTATORS = Set.of(
            "put",
            "forcePut",
            "putAll",
            "putIfAbsent",
            "setValue",
            "remove",
            "clear",
            "replace",
            "replaceAll",
            "compute",
            "computeIfAbsent",
            "computeIfPresent",
            "merge",
            "retainAll",
            "removeAll",
            "removeIf");

    private static final Set<String> BITSET_MUTATORS = Set.of("set", "clear", "flip", "and", "or", "xor", "andNot");

    private static final Set<String> STATE_FIELDS = Set.of("ids", "availabilityMap", "defaultValue", "isFrozen");

    @Override
    public String targetInternalName() {
        return TARGET;
    }

    @Override
    public boolean isEnabled() {
        return TurboConfig.isRegistryEnabled();
    }

    @Override
    public byte[] patch(ClassLoader loader, byte[] basicClass) {
        ClassNode cn = ClassPatcher.readTree(basicClass);

        boolean hasIds = false;
        boolean hasAvail = false;
        boolean hasFrozen = false;
        boolean hasDefaultVal = false;
        for (FieldNode fn : cn.fields) {
            if ("ids".equals(fn.name) && "Lcom/google/common/collect/BiMap;".equals(fn.desc)) {
                hasIds = true;
            } else if ("availabilityMap".equals(fn.name) && "Ljava/util/BitSet;".equals(fn.desc)) {
                hasAvail = true;
            } else if ("isFrozen".equals(fn.name) && "Z".equals(fn.desc)) {
                hasFrozen = true;
            } else if ("defaultValue".equals(fn.name) && ENTRY_DESC.equals(fn.desc)) {
                hasDefaultVal = true;
            }
        }
        if (!hasIds || !hasAvail || !hasFrozen || !hasDefaultVal) {
            TurboConfig.warn("ForgeRegistry field mismatch; skipping ForgeRegistry patch");
            return null;
        }

        // Fail-safe: if any Mixin exposes `ids` or `availabilityMap` directly via an @Accessor getter,
        // or mutates them from a static helper method where `this` is unavailable, skip caching rather
        // than risking unobserved external mutations.
        String unsafeReason = detectUnobservableMutationPath(cn);
        if (unsafeReason != null) {
            TurboConfig.warn("ForgeRegistry has unobservable mutation path (" + unsafeReason
                    + "); skipping ForgeRegistry cache patch");
            return null;
        }

        addCacheFields(cn);
        addHelperMethods(cn);

        boolean patchedIter = false;
        boolean patchedGetId = false;
        boolean patchedGetIdRaw = false;
        boolean patchedGetValueInt = false;
        boolean patchedGetRawInt = false;
        boolean patchedAdd3 = false;
        boolean patchedSync = false;
        int autoInvalidatedMethods = 0;

        for (MethodNode mn : List.copyOf(cn.methods)) {
            if ("<init>".equals(mn.name) || "<clinit>".equals(mn.name) || mn.name.startsWith("ct$")) {
                continue;
            }
            if ("iterator".equals(mn.name) && "()Ljava/util/Iterator;".equals(mn.desc)) {
                patchIterator(mn);
                patchedIter = true;
            } else if ("getID".equals(mn.name) && ("(" + ENTRY_DESC + ")I").equals(mn.desc)) {
                patchGetId(mn, true);
                patchedGetId = true;
            } else if ("getIDRaw".equals(mn.name) && ("(" + ENTRY_DESC + ")I").equals(mn.desc)) {
                patchGetId(mn, false);
                patchedGetIdRaw = true;
            } else if ("getValue".equals(mn.name) && ("(I)" + ENTRY_DESC).equals(mn.desc)) {
                patchGetByInt(mn, true);
                patchedGetValueInt = true;
            } else if ("getRaw".equals(mn.name) && ("(I)" + ENTRY_DESC).equals(mn.desc)) {
                patchGetByInt(mn, false);
                patchedGetRawInt = true;
            } else {
                boolean isAdd3 = "add".equals(mn.name) && ("(I" + ENTRY_DESC + "Ljava/lang/String;)I").equals(mn.desc);
                boolean isSync = "sync".equals(mn.name) && mn.desc.endsWith("L" + TARGET + ";)V");
                if (isAdd3) {
                    patchedAdd3 = true;
                }
                if (isSync) {
                    patchedSync = patchSyncOwnerHoisting(mn);
                }
                if (instrumentMutations(mn)) {
                    autoInvalidatedMethods++;
                }
            }
        }

        if (!patchedIter
                || !patchedGetId
                || !patchedGetIdRaw
                || !patchedGetValueInt
                || !patchedGetRawInt
                || !patchedAdd3) {
            TurboConfig.warn("ForgeRegistry method mismatch (iter=" + patchedIter
                    + ", getID=" + patchedGetId + ", getIDRaw=" + patchedGetIdRaw
                    + ", getValueInt=" + patchedGetValueInt + ", getRawInt=" + patchedGetRawInt
                    + ", add3=" + patchedAdd3 + "); skipping ForgeRegistry patch");
            return null;
        }

        TurboConfig.debugLog("Patched " + TARGET + " (syncOwnerHoisted=" + patchedSync + ", invalidatedMethods="
                + autoInvalidatedMethods + ")");
        return ClassPatcher.writeFrames(loader, cn);
    }

    /**
     * Checks whether any method in {@code ForgeRegistry} (including Mixin-woven accessors/helpers)
     * leaks the raw {@code ids}/{@code availabilityMap} reference or mutates registry state from a static method.
     */
    private static String detectUnobservableMutationPath(ClassNode cn) {
        for (MethodNode mn : cn.methods) {
            if ("<init>".equals(mn.name) || "<clinit>".equals(mn.name) || mn.name.startsWith("ct$")) {
                continue;
            }
            boolean isStatic = (mn.access & ACC_STATIC) != 0;
            boolean readsIds = false;
            boolean readsAvail = false;
            boolean writesState = false;
            boolean hasMapMutator = false;
            boolean hasBitSetMutator = false;

            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof FieldInsnNode fin && TARGET.equals(fin.owner)) {
                    if (fin.getOpcode() == GETFIELD) {
                        if ("ids".equals(fin.name)) {
                            readsIds = true;
                        } else if ("availabilityMap".equals(fin.name)) {
                            readsAvail = true;
                        }
                    } else if (fin.getOpcode() == PUTFIELD && STATE_FIELDS.contains(fin.name)) {
                        writesState = true;
                    }
                } else if (insn instanceof MethodInsnNode min) {
                    if (isMapMutator(min)) {
                        hasMapMutator = true;
                    } else if (isBitSetMutator(min)) {
                        hasBitSetMutator = true;
                    }
                }
            }

            if (isStatic && (writesState || (readsIds && hasMapMutator) || (readsAvail && hasBitSetMutator))) {
                return "static mutator " + mn.name + mn.desc;
            }
            if ((readsIds && returnsMutableMapOrBiMap(mn.desc))
                    || (readsAvail && mn.desc.endsWith(")Ljava/util/BitSet;"))) {
                return "escaping accessor " + mn.name + mn.desc;
            }
        }
        return null;
    }

    private static boolean returnsMutableMapOrBiMap(String desc) {
        return desc.endsWith(")Lcom/google/common/collect/BiMap;")
                || desc.endsWith(")Lcom/google/common/collect/HashBiMap;")
                || desc.endsWith(")Ljava/util/Map;");
    }

    /**
     * Instruments any instance method (vanilla or Mixin-woven) that mutates {@code ids},
     * {@code availabilityMap}, {@code defaultValue}, or {@code isFrozen} so cache invalidation
     * executes immediately after every state write (including mid-method before any subsequent read
     * or callback, and even if a later instruction throws).
     */
    private static boolean instrumentMutations(MethodNode mn) {
        if ((mn.access & (ACC_STATIC | ACC_ABSTRACT | ACC_NATIVE)) != 0 || mn.instructions.size() == 0) {
            return false;
        }

        boolean readsIds = false;
        boolean readsAvail = false;
        List<AbstractInsnNode> stateFieldWrites = new ArrayList<>();
        List<MethodInsnNode> mapMutatorCalls = new ArrayList<>();
        List<MethodInsnNode> bitSetMutatorCalls = new ArrayList<>();

        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof FieldInsnNode fin && TARGET.equals(fin.owner)) {
                if (fin.getOpcode() == GETFIELD) {
                    if ("ids".equals(fin.name)) {
                        readsIds = true;
                    } else if ("availabilityMap".equals(fin.name)) {
                        readsAvail = true;
                    }
                } else if (fin.getOpcode() == PUTFIELD && STATE_FIELDS.contains(fin.name)) {
                    stateFieldWrites.add(fin);
                }
            } else if (insn instanceof MethodInsnNode min) {
                if (isMapMutator(min)) {
                    mapMutatorCalls.add(min);
                } else if (isBitSetMutator(min)) {
                    bitSetMutatorCalls.add(min);
                }
            }
        }

        List<AbstractInsnNode> invalidationPoints = new ArrayList<>(stateFieldWrites);
        if (readsIds) {
            invalidationPoints.addAll(mapMutatorCalls);
        }
        if (readsAvail) {
            invalidationPoints.addAll(bitSetMutatorCalls);
        }

        if (invalidationPoints.isEmpty()) {
            return false;
        }

        // Insert stack-neutral `this.ct$invalidateCache()` immediately AFTER each mutating operation.
        // Because `ALOAD 0; INVOKESPECIAL ct$invalidateCache()V` pushes `this` and pops `this` with void return,
        // any return value already on the operand stack (e.g. from BiMap.put / remove / forcePut) is preserved
        // untouched.
        for (AbstractInsnNode site : invalidationPoints) {
            InsnList inv = new InsnList();
            inv.add(new VarInsnNode(ALOAD, 0));
            inv.add(new MethodInsnNode(INVOKESPECIAL, TARGET, "ct$invalidateCache", "()V", false));
            mn.instructions.insert(site, inv);
        }
        return true;
    }

    private static boolean isMapMutator(MethodInsnNode min) {
        return MAP_OWNERS.contains(min.owner) && MAP_MUTATORS.contains(min.name);
    }

    private static boolean isBitSetMutator(MethodInsnNode min) {
        return "java/util/BitSet".equals(min.owner) && BITSET_MUTATORS.contains(min.name);
    }

    private static void addCacheFields(ClassNode cn) {
        if (cn.fields.stream().noneMatch(f -> FIELD_ITER_CACHE.equals(f.name))) {
            cn.fields.add(new FieldNode(
                    ACC_PRIVATE | ACC_TRANSIENT | ACC_VOLATILE, FIELD_ITER_CACHE, "[Ljava/lang/Object;", null, null));
        }
        if (cn.fields.stream().noneMatch(f -> FIELD_FROZEN_SNAP.equals(f.name))) {
            cn.fields.add(new FieldNode(
                    ACC_PRIVATE | ACC_TRANSIENT | ACC_VOLATILE, FIELD_FROZEN_SNAP, SNAPSHOT_DESC, null, null));
        }
    }

    private static void addHelperMethods(ClassNode cn) {
        if (cn.methods.stream().noneMatch(m -> "ct$invalidateCache".equals(m.name))) {
            MethodVisitor mv = cn.visitMethod(ACC_PRIVATE, "ct$invalidateCache", "()V", null, null);
            mv.visitCode();
            mv.visitVarInsn(ALOAD, 0);
            mv.visitInsn(ACONST_NULL);
            mv.visitFieldInsn(PUTFIELD, TARGET, FIELD_ITER_CACHE, "[Ljava/lang/Object;");
            mv.visitVarInsn(ALOAD, 0);
            mv.visitInsn(ACONST_NULL);
            mv.visitFieldInsn(PUTFIELD, TARGET, FIELD_FROZEN_SNAP, SNAPSHOT_DESC);
            mv.visitInsn(RETURN);
            mv.visitMaxs(2, 1);
            mv.visitEnd();
        }

        if (cn.methods.stream().noneMatch(m -> "ct$getFrozenSnapshot".equals(m.name))) {
            MethodVisitor mv = cn.visitMethod(ACC_PRIVATE, "ct$getFrozenSnapshot", "()" + SNAPSHOT_DESC, null, null);
            mv.visitCode();
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET, FIELD_FROZEN_SNAP, SNAPSHOT_DESC);
            mv.visitVarInsn(ASTORE, 1);
            mv.visitVarInsn(ALOAD, 1);
            Label haveSnap = new Label();
            mv.visitJumpInsn(IFNONNULL, haveSnap);

            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET, "ids", "Lcom/google/common/collect/BiMap;");
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, TARGET, "availabilityMap", "Ljava/util/BitSet;");
            mv.visitMethodInsn(
                    INVOKESTATIC,
                    HELPER,
                    "buildFrozenSnapshot",
                    "(Ljava/util/Map;Ljava/util/BitSet;)" + SNAPSHOT_DESC,
                    false);
            mv.visitVarInsn(ASTORE, 1);

            mv.visitVarInsn(ALOAD, 0);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitFieldInsn(PUTFIELD, TARGET, FIELD_FROZEN_SNAP, SNAPSHOT_DESC);

            mv.visitVarInsn(ALOAD, 0);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitFieldInsn(GETFIELD, SNAPSHOT, "values", "[Ljava/lang/Object;");
            mv.visitFieldInsn(PUTFIELD, TARGET, FIELD_ITER_CACHE, "[Ljava/lang/Object;");

            mv.visitLabel(haveSnap);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitInsn(ARETURN);
            mv.visitMaxs(2, 2);
            mv.visitEnd();
        }

        if (cn.methods.stream().noneMatch(m -> "ct$resolveActiveOwner".equals(m.name))) {
            // Exact same owner resolution as ForgeRegistry.add(int, V)
            MethodVisitor mv = cn.visitMethod(
                    ACC_PRIVATE | ACC_STATIC, "ct$resolveActiveOwner", "()Ljava/lang/String;", null, null);
            mv.visitCode();
            mv.visitMethodInsn(
                    INVOKESTATIC,
                    "net/minecraftforge/fml/common/Loader",
                    "instance",
                    "()Lnet/minecraftforge/fml/common/Loader;",
                    false);
            mv.visitMethodInsn(
                    INVOKEVIRTUAL,
                    "net/minecraftforge/fml/common/Loader",
                    "activeModContainer",
                    "()Lnet/minecraftforge/fml/common/ModContainer;",
                    false);
            mv.visitVarInsn(ASTORE, 0);
            mv.visitVarInsn(ALOAD, 0);
            Label returnNull = new Label();
            mv.visitJumpInsn(IFNULL, returnNull);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitTypeInsn(INSTANCEOF, "net/minecraftforge/fml/common/InjectedModContainer");
            Label notFml = new Label();
            mv.visitJumpInsn(IFEQ, notFml);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitTypeInsn(CHECKCAST, "net/minecraftforge/fml/common/InjectedModContainer");
            mv.visitFieldInsn(
                    GETFIELD,
                    "net/minecraftforge/fml/common/InjectedModContainer",
                    "wrappedContainer",
                    "Lnet/minecraftforge/fml/common/ModContainer;");
            mv.visitTypeInsn(INSTANCEOF, "net/minecraftforge/fml/common/FMLContainer");
            mv.visitJumpInsn(IFNE, returnNull);

            mv.visitLabel(notFml);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitMethodInsn(
                    INVOKEINTERFACE,
                    "net/minecraftforge/fml/common/ModContainer",
                    "getModId",
                    "()Ljava/lang/String;",
                    true);
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "toLowerCase", "()Ljava/lang/String;", false);
            mv.visitInsn(ARETURN);

            mv.visitLabel(returnNull);
            mv.visitInsn(ACONST_NULL);
            mv.visitInsn(ARETURN);
            mv.visitMaxs(2, 1);
            mv.visitEnd();
        }
    }

    private static void patchIterator(MethodNode mn) {
        mn.instructions.clear();
        mn.tryCatchBlocks.clear();
        mn.localVariables = null;

        MethodVisitor mv = mn;
        mv.visitCode();

        // if (this.isFrozen) return arrayIterator(ct$getFrozenSnapshot().values);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "isFrozen", "Z");
        Label unfrozen = new Label();
        mv.visitJumpInsn(IFEQ, unfrozen);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitMethodInsn(INVOKESPECIAL, TARGET, "ct$getFrozenSnapshot", "()" + SNAPSHOT_DESC, false);
        mv.visitFieldInsn(GETFIELD, SNAPSHOT, "values", "[Ljava/lang/Object;");
        mv.visitMethodInsn(INVOKESTATIC, HELPER, "arrayIterator", "([Ljava/lang/Object;)Ljava/util/Iterator;", false);
        mv.visitInsn(ARETURN);

        // Object[] arr = this.ct$iterCache;
        // if (arr == null) { arr = buildValuesSnapshot(ids, availabilityMap); this.ct$iterCache = arr; }
        // return arrayIterator(arr);
        mv.visitLabel(unfrozen);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, FIELD_ITER_CACHE, "[Ljava/lang/Object;");
        mv.visitVarInsn(ASTORE, 1);
        mv.visitVarInsn(ALOAD, 1);
        Label haveArr = new Label();
        mv.visitJumpInsn(IFNONNULL, haveArr);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "ids", "Lcom/google/common/collect/BiMap;");
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, TARGET, "availabilityMap", "Ljava/util/BitSet;");
        mv.visitMethodInsn(
                INVOKESTATIC,
                HELPER,
                "buildValuesSnapshot",
                "(Ljava/util/Map;Ljava/util/BitSet;)[Ljava/lang/Object;",
                false);
        mv.visitVarInsn(ASTORE, 1);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitFieldInsn(PUTFIELD, TARGET, FIELD_ITER_CACHE, "[Ljava/lang/Object;");

        mv.visitLabel(haveArr);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKESTATIC, HELPER, "arrayIterator", "([Ljava/lang/Object;)Ljava/util/Iterator;", false);
        mv.visitInsn(ARETURN);
        mv.visitMaxs(2, 2);
        mv.visitEnd();
    }

    private static void patchGetId(MethodNode mn, boolean withDefaultFallback) {
        int snapSlot = mn.maxLocals;
        int idSlot = mn.maxLocals + 1;
        mn.maxLocals += 2;

        InsnList prefix = new InsnList();
        LabelNode fallback = new LabelNode();

        prefix.add(new VarInsnNode(ALOAD, 0));
        prefix.add(new FieldInsnNode(GETFIELD, TARGET, "isFrozen", "Z"));
        prefix.add(new JumpInsnNode(IFEQ, fallback));

        prefix.add(new VarInsnNode(ALOAD, 0));
        prefix.add(new MethodInsnNode(INVOKESPECIAL, TARGET, "ct$getFrozenSnapshot", "()" + SNAPSHOT_DESC, false));
        prefix.add(new VarInsnNode(ASTORE, snapSlot));

        prefix.add(new VarInsnNode(ALOAD, snapSlot));
        prefix.add(new VarInsnNode(ALOAD, 1));
        prefix.add(new MethodInsnNode(INVOKEVIRTUAL, SNAPSHOT, "getId", "(Ljava/lang/Object;)I", false));
        if (withDefaultFallback) {
            prefix.add(new VarInsnNode(ISTORE, idSlot));
            prefix.add(new VarInsnNode(ILOAD, idSlot));
            LabelNode returnId = new LabelNode();
            prefix.add(new JumpInsnNode(IFGE, returnId));
            prefix.add(new VarInsnNode(ALOAD, 0));
            prefix.add(new FieldInsnNode(GETFIELD, TARGET, "defaultValue", ENTRY_DESC));
            prefix.add(new JumpInsnNode(IFNULL, returnId));
            prefix.add(new VarInsnNode(ALOAD, snapSlot));
            prefix.add(new VarInsnNode(ALOAD, 0));
            prefix.add(new FieldInsnNode(GETFIELD, TARGET, "defaultValue", ENTRY_DESC));
            prefix.add(new MethodInsnNode(INVOKEVIRTUAL, SNAPSHOT, "getId", "(Ljava/lang/Object;)I", false));
            prefix.add(new VarInsnNode(ISTORE, idSlot));
            prefix.add(returnId);
            prefix.add(new VarInsnNode(ILOAD, idSlot));
        }
        prefix.add(new InsnNode(IRETURN));
        prefix.add(fallback);

        mn.instructions.insert(prefix);
    }

    private static void patchGetByInt(MethodNode mn, boolean withDefaultFallback) {
        int valSlot = mn.maxLocals;
        mn.maxLocals += 1;

        InsnList prefix = new InsnList();
        LabelNode fallback = new LabelNode();

        prefix.add(new VarInsnNode(ALOAD, 0));
        prefix.add(new FieldInsnNode(GETFIELD, TARGET, "isFrozen", "Z"));
        prefix.add(new JumpInsnNode(IFEQ, fallback));

        prefix.add(new VarInsnNode(ALOAD, 0));
        prefix.add(new MethodInsnNode(INVOKESPECIAL, TARGET, "ct$getFrozenSnapshot", "()" + SNAPSHOT_DESC, false));
        prefix.add(new VarInsnNode(ILOAD, 1));
        prefix.add(new MethodInsnNode(INVOKEVIRTUAL, SNAPSHOT, "getByIdOrFallback", "(I)Ljava/lang/Object;", false));
        prefix.add(new VarInsnNode(ASTORE, valSlot));

        prefix.add(new VarInsnNode(ALOAD, valSlot));
        prefix.add(new FieldInsnNode(GETSTATIC, HELPER, "FALLBACK_SENTINEL", "Ljava/lang/Object;"));
        prefix.add(new JumpInsnNode(IF_ACMPEQ, fallback));

        if (withDefaultFallback) {
            prefix.add(new VarInsnNode(ALOAD, valSlot));
            LabelNode notNull = new LabelNode();
            prefix.add(new JumpInsnNode(IFNONNULL, notNull));
            prefix.add(new VarInsnNode(ALOAD, 0));
            prefix.add(new FieldInsnNode(GETFIELD, TARGET, "defaultValue", ENTRY_DESC));
            prefix.add(new InsnNode(ARETURN));
            prefix.add(notNull);
        }
        prefix.add(new VarInsnNode(ALOAD, valSlot));
        prefix.add(new TypeInsnNode(CHECKCAST, ENTRY_INTERNAL));
        prefix.add(new InsnNode(ARETURN));
        prefix.add(fallback);

        mn.instructions.insert(prefix);
    }

    private static boolean patchSyncOwnerHoisting(MethodNode mn) {
        String add2Desc = "(I" + ENTRY_DESC + ")I";
        String add3Desc = "(I" + ENTRY_DESC + "Ljava/lang/String;)I";

        List<MethodInsnNode> add2Calls = new ArrayList<>();
        for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode min
                    && TARGET.equals(min.owner)
                    && "add".equals(min.name)
                    && add2Desc.equals(min.desc)) {
                add2Calls.add(min);
            }
        }
        if (add2Calls.isEmpty()) {
            return false;
        }

        int ownerSlot = mn.maxLocals;
        mn.maxLocals += 1;

        InsnList initOwner = new InsnList();
        initOwner.add(new MethodInsnNode(INVOKESTATIC, TARGET, "ct$resolveActiveOwner", "()Ljava/lang/String;", false));
        initOwner.add(new VarInsnNode(ASTORE, ownerSlot));
        mn.instructions.insert(initOwner);

        for (MethodInsnNode call : add2Calls) {
            mn.instructions.insertBefore(call, new VarInsnNode(ALOAD, ownerSlot));
            call.desc = add3Desc;
        }
        return true;
    }
}
