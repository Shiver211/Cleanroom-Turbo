package com.shiver.cleanroomturbo.runtime.mixin;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Releases post-startup Mixin AST ({@code MixinInfo$State.classNode}) for already-applied mixins
 * while leaving mixins with unhandled targets hot in memory, and provides transparent on-demand
 * reloading if an evicted {@code ClassNode} is ever requested later.
 */
public final class MixinMetadataCleaner {

    private static final String STATE_CLASS_NAME = "org.spongepowered.asm.mixin.transformer.MixinInfo$State";
    private static final String CLASS_INFO_CLASS_NAME = "org.spongepowered.asm.mixin.transformer.ClassInfo";
    private static final String ENSURE_METHOD_NAME = "ct$ensureClassNode";

    private static final CopyOnWriteArrayList<TrackedProcessor> PROCESSORS = new CopyOnWriteArrayList<>();
    private static final AtomicBoolean CLEANUP_SCHEDULED = new AtomicBoolean();
    private static final AtomicBoolean WARNED_UNPATCHED = new AtomicBoolean();
    private static final AtomicBoolean WARNED_CLASS_INFO_UNPATCHED = new AtomicBoolean();
    private static final AtomicBoolean WARNED_ASM_TABLE_UNPATCHED = new AtomicBoolean();
    private static final AtomicLong RELOAD_COUNT = new AtomicLong();

    private static final ClassValue<ConfigReflection> CONFIG_REFLECTION = new ClassValue<>() {
        @Override
        protected ConfigReflection computeValue(Class<?> configClass) {
            try {
                Field unhandled = configClass.getDeclaredField("unhandledTargets");
                unhandled.setAccessible(true);
                Field mixins = configClass.getDeclaredField("mixins");
                mixins.setAccessible(true);
                return new ConfigReflection(unhandled, mixins);
            } catch (Throwable t) {
                return null;
            }
        }
    };

    private static final ClassValue<MixinInfoReflection> MIXIN_INFO_REFLECTION = new ClassValue<>() {
        @Override
        protected MixinInfoReflection computeValue(Class<?> mixinInfoClass) {
            try {
                Field targets = mixinInfoClass.getDeclaredField("targetClassNames");
                targets.setAccessible(true);
                Field pending = mixinInfoClass.getDeclaredField("pendingState");
                pending.setAccessible(true);
                Field state = mixinInfoClass.getDeclaredField("state");
                state.setAccessible(true);
                Method getName = null;
                Method load = null;
                try {
                    getName = mixinInfoClass.getMethod("getClassName");
                    getName.setAccessible(true);
                    load = mixinInfoClass.getDeclaredMethod("loadMixinClass", String.class);
                    load.setAccessible(true);
                } catch (Throwable ignored) {
                    getName = null;
                    load = null;
                }
                return new MixinInfoReflection(targets, pending, state, getName, load);
            } catch (Throwable t) {
                return null;
            }
        }
    };

    private static final ClassValue<StateReflection> STATE_REFLECTION = new ClassValue<>() {
        @Override
        protected StateReflection computeValue(Class<?> stateClass) {
            try {
                Field cn = stateClass.getDeclaredField("classNode");
                cn.setAccessible(true);
                int mods = cn.getModifiers();
                boolean mutableVolatile = !Modifier.isFinal(mods) && Modifier.isVolatile(mods);
                boolean hasEnsure = false;
                try {
                    Method ensure = stateClass.getDeclaredMethod(ENSURE_METHOD_NAME);
                    hasEnsure = ensure.getParameterCount() == 0 && ensure.getReturnType() != void.class;
                } catch (NoSuchMethodException ignored) {
                    hasEnsure = false;
                }
                return new StateReflection(cn, mutableVolatile && hasEnsure);
            } catch (Throwable t) {
                return null;
            }
        }
    };

    private record TrackedProcessor(WeakReference<Object> processorRef, WeakReference<List<?>> configsRef) {}

    private record ConfigReflection(Field unhandledTargetsField, Field mixinsField) {}

    private record MixinInfoReflection(
            Field targetClassNamesField,
            Field pendingStateField,
            Field stateField,
            Method getClassNameMethod,
            Method loadMixinClassMethod) {
        boolean reloadAvailable() {
            return getClassNameMethod != null && loadMixinClassMethod != null;
        }
    }

    private record StateReflection(Field classNodeField, boolean patchVerified) {}

    public record CleanupStats(int evicted, int totalScanned, int pendingKept, int skippedReloaded) {}

    private MixinMetadataCleaner() {}

    public static void registerProcessor(Object processor, List<?> configs) {
        if (processor == null || configs == null) {
            return;
        }
        for (TrackedProcessor existing : PROCESSORS) {
            if (existing.processorRef.get() == processor) {
                return;
            }
        }
        PROCESSORS.add(new TrackedProcessor(new WeakReference<>(processor), new WeakReference<>(configs)));
    }

    public static void scheduleAfterStartup() {
        scheduleAfterStartup(null);
    }

    public static void scheduleAfterStartup(ClassLoader gameLoader) {
        if (!TurboConfig.isCleanmixMemoryEnabled() || !CLEANUP_SCHEDULED.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                .daemon()
                .name("CleanroomTurbo-mixin-cleanup")
                .factory());
        executor.schedule(
                () -> {
                    try {
                        cleanupNow();
                        if (gameLoader != null) {
                            cleanupAsmDataTable(gameLoader);
                        }
                    } catch (Throwable t) {
                        TurboConfig.warn("Mixin metadata cleanup failed", t);
                    } finally {
                        executor.shutdown();
                    }
                },
                5,
                TimeUnit.SECONDS);
    }

    public static CleanupStats cleanupNow() {
        RefmapCache.clearCache();

        int evicted = 0;
        int totalScanned = 0;
        int pendingKept = 0;
        int skippedReloaded = 0;
        boolean anySnapshotFailed = false;
        Set<String> unhandledInternalNames = new HashSet<>();
        Set<ClassLoader> processorLoaders = Collections.newSetFromMap(new IdentityHashMap<>());

        for (TrackedProcessor tracked : PROCESSORS) {
            Object processor = tracked.processorRef.get();
            List<?> configs = tracked.configsRef.get();
            if (processor == null || configs == null) {
                PROCESSORS.remove(tracked);
                continue;
            }
            ClassLoader procLoader = processor.getClass().getClassLoader();
            if (procLoader != null) {
                processorLoaders.add(procLoader);
            }
            List<?> configSnapshot = snapshotList(configs);
            if (configSnapshot == null) {
                anySnapshotFailed = true;
                TurboConfig.debugLog("Skipping MixinProcessor during metadata cleanup due to concurrent config updates");
                continue;
            }
            for (Object cfg : configSnapshot) {
                if (cfg == null) {
                    continue;
                }
                try {
                    ConfigReflection cfgRefl = CONFIG_REFLECTION.get(cfg.getClass());
                    if (cfgRefl == null) {
                        continue;
                    }
                    Set<?> rawUnhandled = (Set<?>) cfgRefl.unhandledTargetsField().get(cfg);
                    List<?> rawMixins = (List<?>) cfgRefl.mixinsField().get(cfg);
                    if (rawMixins == null) {
                        continue;
                    }
                    Set<String> unhandledSnapshot = snapshotStrings(rawUnhandled);
                    if (unhandledSnapshot == null) {
                        anySnapshotFailed = true;
                        TurboConfig.debugLog(
                                "Skipping MixinConfig during metadata cleanup: failed to snapshot unhandledTargets");
                        continue;
                    }
                    for (String target : unhandledSnapshot) {
                        unhandledInternalNames.add(target.replace('.', '/'));
                    }
                    List<?> mixinSnapshot = snapshotList(rawMixins);
                    if (mixinSnapshot == null) {
                        anySnapshotFailed = true;
                        TurboConfig.debugLog("Skipping MixinConfig during metadata cleanup: failed to snapshot mixins");
                        continue;
                    }

                    for (Object mixinInfo : mixinSnapshot) {
                        if (mixinInfo == null) {
                            continue;
                        }
                        totalScanned++;
                        MixinInfoReflection mixinRefl = MIXIN_INFO_REFLECTION.get(mixinInfo.getClass());
                        if (mixinRefl == null) {
                            continue;
                        }

                        if (mixinRefl.pendingStateField().get(mixinInfo) != null) {
                            pendingKept++;
                            continue;
                        }
                        Object state = mixinRefl.stateField().get(mixinInfo);
                        if (state == null) {
                            continue;
                        }
                        if (!STATE_CLASS_NAME.equals(state.getClass().getName())) {
                            skippedReloaded++;
                            continue;
                        }
                        StateReflection stateRefl = STATE_REFLECTION.get(state.getClass());
                        if (stateRefl == null || !stateRefl.patchVerified() || !mixinRefl.reloadAvailable()) {
                            if (WARNED_UNPATCHED.compareAndSet(false, true)) {
                                TurboConfig.warn(
                                        "Skipping Mixin ClassNode eviction: MixinInfo$State patch or reload methods unavailable");
                            }
                            continue;
                        }
                        if (!unhandledSnapshot.isEmpty()
                                && hasUnhandledTarget(mixinInfo, mixinRefl, unhandledSnapshot)) {
                            pendingKept++;
                            continue;
                        }
                        synchronized (mixinInfo) {
                            if (stateRefl.classNodeField().get(state) != null) {
                                stateRefl.classNodeField().set(state, null);
                                evicted++;
                            }
                        }
                    }
                } catch (Throwable t) {
                    anySnapshotFailed = true;
                    TurboConfig.debugLog("Skipping MixinConfig during metadata cleanup: " + t);
                }
            }
        }

        if (totalScanned > 0) {
            TurboConfig.info("Mixin metadata cleanup: evicted " + evicted + "/" + totalScanned
                    + " applied Mixin ClassNodes (pendingKept=" + pendingKept
                    + ", skippedReloaded=" + skippedReloaded + ")");
        }
        if (!anySnapshotFailed) {
            for (ClassLoader loader : processorLoaders) {
                cleanupClassInfoCache(loader, unhandledInternalNames);
            }
        }
        return new CleanupStats(evicted, totalScanned, pendingKept, skippedReloaded);
    }

    public record ClassInfoCleanupStats(int evictedEntries, int evictedNulls, int clearedFrames, int remainingEntries) {}

    /**
     * Evicts non-mixin, non-target helper entries from {@code ClassInfo.cache} (only when
     * {@link com.shiver.cleanroomturbo.patch.mixin.ClassInfoPatcher} has wrapped the cache in a
     * synchronized map) and trims {@code FrameData} lists on already-applied target classes.
     *
     * <p>Runs once 5 seconds after {@code LoaderState.AVAILABLE}. Note that upstream
     * {@code ClassInfo.forName} does non-atomic {@code get}/{@code containsKey} and
     * {@code ClassInfo$Method.frames} is an unsynchronized {@link ArrayList}, so this pass
     * strictly limits frame trimming to classes with already-applied mixins and no pending
     * unhandled targets.</p>
     */
    public static ClassInfoCleanupStats cleanupClassInfoCache(
            ClassLoader loader, Set<String> unhandledInternalNames) {
        if (loader == null) {
            return new ClassInfoCleanupStats(0, 0, 0, 0);
        }
        try {
            Class<?> classInfoClass = Class.forName(CLASS_INFO_CLASS_NAME, false, loader);
            Field cacheField = classInfoClass.getDeclaredField("cache");
            cacheField.setAccessible(true);
            Object rawCache = cacheField.get(null);
            if (!(rawCache instanceof Map<?, ?> cache)) {
                return new ClassInfoCleanupStats(0, 0, 0, 0);
            }
            if (!cache.getClass().getName().contains("Synchronized")) {
                if (WARNED_CLASS_INFO_UNPATCHED.compareAndSet(false, true)) {
                    TurboConfig.warn(
                            "Skipping ClassInfo.cache cleanup: ClassInfoPatcher synchronized map wrapper unavailable");
                }
                return new ClassInfoCleanupStats(0, 0, 0, cache.size());
            }

            Field objectField = classInfoClass.getDeclaredField("OBJECT");
            objectField.setAccessible(true);
            Object objectInfo = objectField.get(null);

            Field isMixinField = classInfoClass.getDeclaredField("isMixin");
            isMixinField.setAccessible(true);
            Field mixinsField = classInfoClass.getDeclaredField("mixins");
            mixinsField.setAccessible(true);
            Field appliedMixinsField = classInfoClass.getDeclaredField("appliedMixins");
            appliedMixinsField.setAccessible(true);
            Field methodsField = classInfoClass.getDeclaredField("methods");
            methodsField.setAccessible(true);
            Field initialisersField = classInfoClass.getDeclaredField("initialisers");
            initialisersField.setAccessible(true);

            // Resolve frames directly on ClassInfo$Method rather than methodObj.getClass(),
            // because CleanMix subclasses such as ClassInfo$InterfaceMethod do not declare frames.
            Field framesField = null;
            try {
                Class<?> methodClass = Class.forName(CLASS_INFO_CLASS_NAME + "$Method", false, loader);
                framesField = methodClass.getDeclaredField("frames");
                framesField.setAccessible(true);
            } catch (Throwable ignored) {
                framesField = null;
            }

            int evictedEntries = 0;
            int evictedNulls = 0;
            int clearedFrames = 0;
            int remaining;

            synchronized (cache) {
                // In CleanMix / Sponge Mixin, MixinInfo.postApply() calls this.info.addAppliedMixin(this),
                // recording applied mixins on the Mixin's own ClassInfo rather than on the target's ClassInfo.
                // Collect all applied MixinInfo instances across cache entries so target checks work accurately.
                Set<Object> appliedMixinInfos = new HashSet<>();
                for (Object value : cache.values()) {
                    if (value == null || value == objectInfo) {
                        continue;
                    }
                    Set<?> applied = (Set<?>) appliedMixinsField.get(value);
                    if (applied != null && !applied.isEmpty()) {
                        appliedMixinInfos.addAll(applied);
                    }
                }

                Iterator<? extends Map.Entry<?, ?>> it = cache.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<?, ?> entry = it.next();
                    Object key = entry.getKey();
                    Object value = entry.getValue();
                    if (value == objectInfo || "java/lang/Object".equals(key)) {
                        continue;
                    }
                    if (value == null) {
                        it.remove();
                        evictedNulls++;
                        continue;
                    }
                    boolean isMixin = isMixinField.getBoolean(value);
                    if (isMixin) {
                        continue;
                    }
                    String internalName = key instanceof String s ? s : null;
                    if (internalName != null && unhandledInternalNames.contains(internalName)) {
                        continue;
                    }
                    Set<?> mixins = (Set<?>) mixinsField.get(value);
                    Set<?> applied = (Set<?>) appliedMixinsField.get(value);
                    boolean hasAppliedOnTarget = applied != null && !applied.isEmpty();
                    boolean hasPrepared = mixins != null && !mixins.isEmpty();
                    if (!hasPrepared && !hasAppliedOnTarget) {
                        it.remove();
                        evictedEntries++;
                        continue;
                    }
                    // Only trim FrameData when every mixin targeting this class has been applied
                    // (and this target is no longer in unhandledTargets), never for prepared-only targets.
                    boolean allMixinsApplied =
                            hasPrepared ? appliedMixinInfos.containsAll(mixins) : hasAppliedOnTarget;
                    if (framesField == null || !allMixinsApplied) {
                        continue;
                    }
                    for (Object setObj : new Object[] {methodsField.get(value), initialisersField.get(value)}) {
                        if (!(setObj instanceof Set<?> methodSet) || methodSet.isEmpty()) {
                            continue;
                        }
                        for (Object methodObj : methodSet) {
                            if (methodObj == null || !framesField.getDeclaringClass().isInstance(methodObj)) {
                                continue;
                            }
                            Object framesObj = framesField.get(methodObj);
                            if (framesObj instanceof ArrayList<?> frameList && !frameList.isEmpty()) {
                                clearedFrames += frameList.size();
                                frameList.clear();
                                frameList.trimToSize();
                            }
                        }
                    }
                }
                remaining = cache.size();
            }

            if (evictedEntries > 0 || evictedNulls > 0 || clearedFrames > 0) {
                TurboConfig.info("Mixin ClassInfo cleanup: evicted=" + evictedEntries
                        + ", evictedNulls=" + evictedNulls
                        + ", clearedFrames=" + clearedFrames
                        + ", remaining=" + remaining);
            }
            return new ClassInfoCleanupStats(evictedEntries, evictedNulls, clearedFrames, remaining);
        } catch (ClassNotFoundException ignored) {
            return new ClassInfoCleanupStats(0, 0, 0, 0);
        } catch (Throwable t) {
            TurboConfig.debugLog("Skipping ClassInfo.cache cleanup: " + t);
            return new ClassInfoCleanupStats(0, 0, 0, 0);
        }
    }

    /**
     * Clears the lazily-rebuilt {@code ASMDataTable.containerAnnotationData} duplicate map after
     * startup completes while leaving {@code globalAnnotationData} intact. If anything ever calls
     * {@code getAnnotationsFor(ModContainer)} later, Forge transparently rebuilds it.
     */
    public static boolean cleanupAsmDataTable(ClassLoader loader) {
        if (loader == null) {
            return false;
        }
        try {
            Class<?> loaderClass = Class.forName("net.minecraftforge.fml.common.Loader", false, loader);
            Field instanceField = loaderClass.getDeclaredField("instance");
            instanceField.setAccessible(true);
            Object loaderInstance = instanceField.get(null);
            if (loaderInstance == null) {
                return false;
            }
            Field discovererField = loaderClass.getDeclaredField("discoverer");
            discovererField.setAccessible(true);
            Object discoverer = discovererField.get(loaderInstance);
            if (discoverer == null) {
                return false;
            }
            Method getAsmTable = discoverer.getClass().getMethod("getASMTable");
            getAsmTable.setAccessible(true);
            Object asmTable = getAsmTable.invoke(discoverer);
            return clearAsmDataTableContainerCache(asmTable);
        } catch (ClassNotFoundException ignored) {
            return false;
        } catch (Throwable t) {
            TurboConfig.debugLog("Skipping ASMDataTable cleanup: " + t);
            return false;
        }
    }

    public static boolean clearAsmDataTableContainerCache(Object asmTable) {
        if (asmTable == null) {
            return false;
        }
        try {
            Class<?> tableClass = asmTable.getClass();
            try {
                tableClass.getDeclaredField("stellar_core$atomicRef");
                // StellarCore's MixinASMDataTable keeps reading non-volatile containerAnnotationData
                // directly alongside stellar_core$atomicRef, so clearing only the atomic ref would
                // not release memory while mutating containerAnnotationData would be racy.
                TurboConfig.debugLog(
                        "Skipping ASMDataTable cleanup: StellarCore MixinASMDataTable retains non-volatile containerAnnotationData");
                return false;
            } catch (NoSuchFieldException ignored) {
                // StellarCore MixinASMDataTable not applied
            }

            Field containerDataField = tableClass.getDeclaredField("containerAnnotationData");
            containerDataField.setAccessible(true);
            // Fail closed unless AsmDataTablePatcher made containerAnnotationData volatile and
            // cached it in a local variable inside getAnnotationsFor() to eliminate the NPE race.
            if (!Modifier.isVolatile(containerDataField.getModifiers())) {
                if (WARNED_ASM_TABLE_UNPATCHED.compareAndSet(false, true)) {
                    TurboConfig.warn(
                            "Skipping ASMDataTable cleanup: AsmDataTablePatcher volatile single-read patch unavailable");
                }
                return false;
            }

            if (containerDataField.get(asmTable) != null) {
                containerDataField.set(asmTable, null);
                TurboConfig.info("Forge ASMDataTable cleanup: cleared lazy containerAnnotationData cache");
                return true;
            }
            return false;
        } catch (Throwable t) {
            TurboConfig.debugLog("Skipping ASMDataTable container cache cleanup: " + t);
            return false;
        }
    }

    /**
     * Transparent fallback invoked by patched {@code MixinInfo$State.ct$ensureClassNode()} if an
     * evicted {@code ClassNode} is requested again later. Double-checked locking, reload, and
     * field write-back all execute inside the same {@code synchronized(mixinInfo)} monitor so
     * concurrent callers never duplicate reloads or observe different instances.
     */
    public static Object reloadClassNode(Object state, Object mixinInfo) {
        if (state == null || mixinInfo == null) {
            throw new IllegalStateException("Cannot reload ClassNode for null state/MixinInfo");
        }
        synchronized (mixinInfo) {
            try {
                StateReflection stateRefl = STATE_REFLECTION.get(state.getClass());
                if (stateRefl == null) {
                    throw new IllegalStateException(
                            "MixinInfo$State.classNode field unavailable on " + state.getClass().getName());
                }
                Object existing = stateRefl.classNodeField().get(state);
                if (existing != null) {
                    return existing;
                }
                MixinInfoReflection mixinRefl = MIXIN_INFO_REFLECTION.get(mixinInfo.getClass());
                if (mixinRefl == null || !mixinRefl.reloadAvailable()) {
                    throw new IllegalStateException(
                            "MixinInfo reload methods unavailable on " + mixinInfo.getClass().getName());
                }
                String className = (String) mixinRefl.getClassNameMethod().invoke(mixinInfo);
                Object reloaded = mixinRefl.loadMixinClassMethod().invoke(mixinInfo, className);
                if (reloaded == null) {
                    throw new IllegalStateException("loadMixinClass returned null for " + className);
                }
                stateRefl.classNodeField().set(state, reloaded);
                RELOAD_COUNT.incrementAndGet();
                TurboConfig.debugLog("Lazily reloaded evicted Mixin ClassNode for " + className);
                return reloaded;
            } catch (RuntimeException e) {
                throw e;
            } catch (Throwable t) {
                throw new IllegalStateException("Failed to lazily reload evicted Mixin ClassNode", t);
            }
        }
    }

    public static long reloadCount() {
        return RELOAD_COUNT.get();
    }

    public static void resetForTest() {
        PROCESSORS.clear();
        CLEANUP_SCHEDULED.set(false);
        WARNED_UNPATCHED.set(false);
        WARNED_CLASS_INFO_UNPATCHED.set(false);
        WARNED_ASM_TABLE_UNPATCHED.set(false);
        RELOAD_COUNT.set(0);
    }

    private static boolean hasUnhandledTarget(
            Object mixinInfo, MixinInfoReflection mixinRefl, Set<String> unhandledNames)
            throws IllegalAccessException {
        List<?> targets = (List<?>) mixinRefl.targetClassNamesField().get(mixinInfo);
        if (targets == null || targets.isEmpty()) {
            return false;
        }
        List<?> targetSnapshot = snapshotList(targets);
        if (targetSnapshot == null) {
            // Fail safe: if targetClassNames cannot be snapshotted cleanly, keep classNode hot.
            return true;
        }
        for (Object target : targetSnapshot) {
            if (target instanceof String s) {
                if (unhandledNames.contains(s)
                        || unhandledNames.contains(s.replace('/', '.'))
                        || unhandledNames.contains(s.replace('.', '/'))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns a point-in-time snapshot of {@code source}, or {@code null} if repeated
     * {@link ConcurrentModificationException}s prevent a consistent read.
     */
    private static List<?> snapshotList(List<?> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyList();
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return new ArrayList<>(source);
            } catch (ConcurrentModificationException ignored) {
                // retry briefly if a class load is concurrently modifying the list
            }
        }
        return null;
    }

    /**
     * Returns a point-in-time snapshot of {@code source}, or {@code null} if repeated
     * {@link ConcurrentModificationException}s prevent a consistent read.
     */
    private static Set<String> snapshotStrings(Set<?> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptySet();
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                Set<String> copy = new HashSet<>(source.size());
                for (Object item : source) {
                    if (item instanceof String s) {
                        copy.add(s);
                    }
                }
                return copy;
            } catch (ConcurrentModificationException ignored) {
                // retry briefly if unhandledTargets is concurrently updated
            }
        }
        return null;
    }
}
