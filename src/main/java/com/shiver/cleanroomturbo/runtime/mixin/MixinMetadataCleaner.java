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
import java.util.List;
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
    private static final String ENSURE_METHOD_NAME = "ct$ensureClassNode";

    private static final CopyOnWriteArrayList<TrackedProcessor> PROCESSORS = new CopyOnWriteArrayList<>();
    private static final AtomicBoolean CLEANUP_SCHEDULED = new AtomicBoolean();
    private static final AtomicBoolean WARNED_UNPATCHED = new AtomicBoolean();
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

        for (TrackedProcessor tracked : PROCESSORS) {
            Object processor = tracked.processorRef.get();
            List<?> configs = tracked.configsRef.get();
            if (processor == null || configs == null) {
                PROCESSORS.remove(tracked);
                continue;
            }
            List<?> configSnapshot = snapshotList(configs);
            if (configSnapshot == null) {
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
                        TurboConfig.debugLog(
                                "Skipping MixinConfig during metadata cleanup: failed to snapshot unhandledTargets");
                        continue;
                    }
                    List<?> mixinSnapshot = snapshotList(rawMixins);
                    if (mixinSnapshot == null) {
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
                    TurboConfig.debugLog("Skipping MixinConfig during metadata cleanup: " + t);
                }
            }
        }

        if (totalScanned > 0) {
            TurboConfig.info("Mixin metadata cleanup: evicted " + evicted + "/" + totalScanned
                    + " applied Mixin ClassNodes (pendingKept=" + pendingKept
                    + ", skippedReloaded=" + skippedReloaded + ")");
        }
        return new CleanupStats(evicted, totalScanned, pendingKept, skippedReloaded);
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
