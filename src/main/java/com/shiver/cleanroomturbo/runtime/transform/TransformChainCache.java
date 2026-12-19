package com.shiver.cleanroomturbo.runtime.transform;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.runtime.bytecode.DeobfRuntimeHelper;
import com.shiver.cleanroomturbo.runtime.cache.FastHash;
import com.shiver.cleanroomturbo.runtime.cache.PersistentByteCache;
import com.shiver.cleanroomturbo.runtime.cache.RuntimeDiskCaches;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

public final class TransformChainCache {
    private static final String FORGE = "net.minecraftforge.fml.common.asm.transformers.";
    private static final String ANGELICA =
            "com.gtnewhorizons.angelica.loading.fml.transformers.AngelicaRedirectorTransformer";
    private static final String COLOR = "com.isgk.colorblock.core.transformer.ColorBlockTransformer";
    private static final String MIXIN = "org.spongepowered.asm.mixin.transformer.Proxy";
    private static final String FOAMFIX = "pl.asie.foamfix.coremod.FoamFixTransformer";
    private static final String FOAMFIX_AT = "pl.asie.foamfix.coremod.FoamFixAT";

    private static final Map<String, String> GUARDED = Map.of(
            FORGE + "AccessTransformer",
            "e343b4cb8ea8b33909b7c60947ffa62e094946637ff81ac250196478700ed331",
            FORGE + "ModAccessTransformer",
            "cb9b4145a0902d24eaa892f7590089cc3e6fa82f4cef4c84a6483dc0abf6d8e7",
            FORGE + "DeobfuscationTransformer",
            "6429827ce9ec51c477bda8eb5e73c938a90bed963c1eeeedabebb05767fb0190",
            MIXIN,
            "f98512c1186198aee2e62a84426db3c4e1ff46d6a180f333817568c108bf788b");

    private static final Map<String, String> PURE = Map.ofEntries(
            Map.entry(
                    FORGE + "SoundEngineFixTransformer",
                    "ff18fbee6467f83b9e875fb57d61211c1086c337912cf7f227652c3cde8db821"),
            Map.entry(
                    FORGE + "EventSubscriberTransformer",
                    "fe33fc2eef25c1529ee8f7d29e297dc0e4de202e93199c7b97a6bb75c36e1f43"),
            Map.entry(FORGE + "SideTransformer", "53e75fc567f9164987ced375780427b48ea0e2bba2c8d82f067e2fd7e1972a72"),
            Map.entry(FORGE + "MarkerTransformer", "4e6cfcb07fc52cb7ad5e79c49a5e2f53b18afba64b8be1eec67b23a6f779a163"),
            Map.entry(
                    FORGE + "ItemBlockSpecialTransformer",
                    "1b75fd57191217b56b531b65c1fdecbd6470b541f33cd319f7997506fbcd359f"),
            Map.entry(
                    FORGE + "ItemBlockTransformer", "c4ccbe41f8f92a3429b3cfc2482a441a59a73137162679039aefb73764adc306"),
            Map.entry(
                    FORGE + "ItemStackTransformer", "3e9034cfaa146ee5b4e22e9110208029c983a7ca70fafe3600935ea8354ba05c"),
            Map.entry(
                    FORGE + "PotionEffectTransformer",
                    "05940cb2e0535dddd5a6f4d131800062207131f7bf2db343edf9f1f34d6bd37a"),
            Map.entry(
                    FORGE + "TerminalTransformer", "5e1384350db74dceffa7d468f96f6a9dd111de2bd472d9363ee5f76ab1967f19"),
            Map.entry(COLOR, "357cc9fd8c5707572e923b45c39c51760d7f7292f1a6d4627a84391f99600135"),
            Map.entry(ANGELICA, "80354ade743a1f9cae56d91f7a794ed2f1916724052f14525205fb79d2920f9e"));

    private static final LongAdder hits = new LongAdder();
    private static final LongAdder unchangedHits = new LongAdder();
    private static final LongAdder misses = new LongAdder();
    private static final LongAdder stores = new LongAdder();
    private static final LongAdder skippedNodes = new LongAdder();
    private static final LongAdder liveNodes = new LongAdder();
    private static final LongAdder calls = new LongAdder();
    private static final LongAdder cachedCalls = new LongAdder();

    public record Stats(
            long hits,
            long unchangedHits,
            long misses,
            long stores,
            long skippedNodes,
            long liveNodes,
            long calls,
            long cachedCalls) {}

    @FunctionalInterface
    interface Context {
        String read(Object transformer) throws Throwable;
    }

    record Node(
            MethodHandle invoke,
            String implementation,
            String environment,
            MethodHandle rules,
            Context context,
            Field delegate,
            String logicalName,
            boolean eligible,
            boolean replay,
            boolean allowedChanges,
            boolean legacyDirect) {
        Node(
                MethodHandle invoke,
                String implementation,
                String environment,
                MethodHandle rules,
                Context context,
                Field delegate,
                String logicalName,
                boolean eligible,
                boolean replay,
                boolean allowedChanges) {
            this(
                    invoke,
                    implementation,
                    environment,
                    rules,
                    context,
                    delegate,
                    logicalName,
                    eligible,
                    replay,
                    allowedChanges,
                    false);
        }

        Node withDelegatedInvoke(MethodHandle legacyInvoke) {
            return new Node(
                    legacyInvoke,
                    implementation,
                    environment,
                    rules,
                    context,
                    delegate,
                    logicalName,
                    eligible,
                    replay,
                    false,
                    true);
        }

        // Only direct, fingerprint-checked Forge implementations read their checkpoint without retaining it.
        boolean readOnlyReplay() {
            return !legacyDirect
                    && eligible
                    && replay
                    && delegate == null
                    && (logicalName.equals(FORGE + "AccessTransformer")
                            || logicalName.equals(FORGE + "ModAccessTransformer")
                            || logicalName.equals(FORGE + "DeobfuscationTransformer"));
        }

        boolean isFastDeobf() {
            return !legacyDirect
                    && eligible
                    && replay
                    && delegate == null
                    && logicalName.equals(FORGE + "DeobfuscationTransformer");
        }

        boolean isVerifiedAt() {
            return !legacyDirect
                    && eligible
                    && replay
                    && rules != null
                    && (logicalName.equals(FORGE + "AccessTransformer")
                            || logicalName.equals(FORGE + "ModAccessTransformer")
                            || logicalName.equals(FOAMFIX_AT));
        }

        boolean isFoamFix() {
            return !legacyDirect && logicalName.equals(FOAMFIX);
        }

        // Single-node regions containing only one of Forge's already inline-fast-skipped transformers are
        // orders of magnitude faster to run directly (~50 ns) than hashing and querying CompleteTransformCache (~5 us).
        boolean isTrivialFastForge() {
            return !legacyDirect
                    && eligible
                    && delegate == null
                    && (logicalName.equals(FORGE + "SideTransformer")
                            || logicalName.equals(FORGE + "EventSubscriberTransformer")
                            || logicalName.equals(FORGE + "MarkerTransformer")
                            || logicalName.equals(FORGE + "SoundEngineFixTransformer")
                            || logicalName.equals(FORGE + "TerminalTransformer")
                            || logicalName.equals(FORGE + "AccessTransformer")
                            || logicalName.equals(FORGE + "ModAccessTransformer"));
        }

        TransformSnapshotCache.RuleState[] readRules(Object owner, String name, String target) throws Throwable {
            // Marker uses the original name. AT reads modifiers.get(transformedName).
            String key = logicalName.equals(FORGE + "MarkerTransformer") ? name : target;
            return (TransformSnapshotCache.RuleState[]) rules.invokeExact(owner, key);
        }
    }

    private static final int[] EMPTY_INTS = new int[0];

    record Region(
            int start,
            int end,
            int[] contextual,
            int[] mixins,
            ConcurrentHashMap<String, String> staticContextCache,
            Region preMixin) {
        Region(int start, int end, int[] contextual, int[] mixins) {
            this(start, end, contextual, mixins, new ConcurrentHashMap<>(8), null);
        }

        Region(int start, int end, int[] contextual, int[] mixins, Region preMixin) {
            this(start, end, contextual, mixins, new ConcurrentHashMap<>(8), preMixin);
        }
    }

    record Plan(Region[] regions, int[] ends) {
        static Plan compile(Node[] nodes) {
            return compile(nodes, null);
        }

        static Plan compile(Node[] nodes, Object[] subjects) {
            int[] contexts = new int[nodes.length];
            int[] mixins = new int[nodes.length];
            int[] ends = new int[nodes.length];
            Region[] regions = new Region[nodes.length];
            for (int i = 0; i < nodes.length; ) {
                if (!nodes[i].eligible) {
                    i++;
                    continue;
                }
                int start = i;
                int c = 0;
                int m = 0;
                while (i < nodes.length && nodes[i].eligible) {
                    Node node = nodes[i];
                    if (node.context != null || node.rules != null) {
                        contexts[c++] = i;
                    }
                    if (node.logicalName.equals(MIXIN)
                            && (subjects == null
                                    || i >= subjects.length
                                    || MixinCacheGuard.isActiveProxy(subjects[i]))) {
                        mixins[m++] = i;
                    }
                    i++;
                }
                if (nodes.length > 1 && i - start == 1 && nodes[start].isTrivialFastForge()) {
                    continue;
                }
                int[] regionContexts = Arrays.copyOf(contexts, c);
                int[] regionMixins = Arrays.copyOf(mixins, m);
                Region preMixin = null;
                if (regionMixins.length > 0) {
                    int firstMixin = regionMixins[0];
                    if (firstMixin > start && !(firstMixin - start == 1 && nodes[start].isTrivialFastForge())) {
                        int preCount = 0;
                        while (preCount < regionContexts.length && regionContexts[preCount] < firstMixin) {
                            preCount++;
                        }
                        preMixin = new Region(start, firstMixin, Arrays.copyOf(regionContexts, preCount), EMPTY_INTS);
                    }
                }
                regions[start] = new Region(start, i, regionContexts, regionMixins, preMixin);
            }
            for (int i = nodes.length - 1; i >= 0; i--) {
                ends[i] = !nodes[i].eligible || nodes[i].environment.isEmpty()
                        ? i
                        : i + 1 == nodes.length ? i + 1 : ends[i + 1];
            }
            return new Plan(regions, ends);
        }
    }

    record Pipeline(List<?> source, Object[] instances, Object[] subjects, Node[] nodes, String signature, Plan plan) {
        Pipeline(List<?> source, Object[] instances, Object[] subjects, Node[] nodes, String signature) {
            this(source, instances, subjects, nodes, signature, Plan.compile(nodes, subjects));
        }
    }

    private static final Map<String, String> nodeStatus = new ConcurrentHashMap<>();

    public static Map<String, String> nodeStatus() {
        return new TreeMap<>(nodeStatus);
    }

    private record Pending(List<?> source, Object[] instances, CompletableFuture<Pipeline> ready) {}

    record DelegatedLock(Object lock, Object provider, Object[] handles, boolean[] reentrant) {}

    private static volatile Pending previous;
    private static volatile Pending previousDelegated;
    private static final ThreadLocal<Boolean> buildingPipeline = ThreadLocal.withInitial(() -> false);

    private static final MethodType INVOKE =
            MethodType.methodType(byte[].class, Object.class, String.class, String.class, byte[].class);
    private static final MethodType RULES_MT =
            MethodType.methodType(TransformSnapshotCache.RuleState[].class, Object.class, String.class);
    private static final MethodType GET_OBJ = MethodType.methodType(Object.class, Object.class);
    private static final MethodType VOID_OBJ = MethodType.methodType(void.class, Object.class);
    private static final MethodType BOOL_OBJ = MethodType.methodType(boolean.class, Object.class);
    private static final MethodType STR_OBJ = MethodType.methodType(String.class, Object.class);
    private static final MethodType VOID_OBJ_STR = MethodType.methodType(void.class, Object.class, String.class);

    private static final ClassValue<MethodHandle> LEGACY_UNWRAPPERS = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            if (!"org.spongepowered.asm.service.mojang.LegacyTransformerHandle".equals(type.getName())) {
                return null;
            }
            try {
                return MethodHandles.lookup().unreflectGetter(field(type, "transformer")).asType(GET_OBJ);
            } catch (Throwable ignored) {
                return null;
            }
        }
    };

    private static final ClassValue<MethodHandle> LOCK_CLEAR = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            try {
                Method m = type.getMethod("clear");
                m.setAccessible(true);
                return MethodHandles.lookup().unreflect(m).asType(VOID_OBJ);
            } catch (Throwable ignored) {
                return null;
            }
        }
    };

    private static final ClassValue<MethodHandle> LOCK_IS_SET = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            try {
                Method m = type.getMethod("isSet");
                m.setAccessible(true);
                return MethodHandles.lookup().unreflect(m).asType(BOOL_OBJ);
            } catch (Throwable ignored) {
                return null;
            }
        }
    };

    private static final ClassValue<MethodHandle> LEGACY_GET_NAME = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            try {
                Method m = type.getMethod("getName");
                m.setAccessible(true);
                return MethodHandles.lookup().unreflect(m).asType(STR_OBJ);
            } catch (Throwable ignored) {
                return null;
            }
        }
    };

    private static final ClassValue<MethodHandle> ADD_EXCLUSION = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            try {
                Method m = type.getMethod("addTransformerExclusion", String.class);
                m.setAccessible(true);
                return MethodHandles.lookup().unreflect(m).asType(VOID_OBJ_STR);
            } catch (Throwable ignored) {
                return null;
            }
        }
    };

    private static final ClassValue<MethodHandle> INVOKERS = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            try {
                Class<?> api =
                        Class.forName("net.minecraft.launchwrapper.IClassTransformer", false, type.getClassLoader());
                if (api.isAssignableFrom(type)) {
                    return MethodHandles.publicLookup()
                            .findVirtual(
                                    api,
                                    "transform",
                                    MethodType.methodType(byte[].class, String.class, String.class, byte[].class))
                            .asType(INVOKE);
                }
            } catch (ReflectiveOperationException ignored) {
                // Fall through to ILegacyClassTransformer.
            }
            return LEGACY_INVOKERS.get(type);
        }
    };

    private static final ClassValue<MethodHandle> LEGACY_INVOKERS = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            try {
                Class<?> legacyApi = Class.forName(
                        "org.spongepowered.asm.service.ILegacyClassTransformer", false, type.getClassLoader());
                return MethodHandles.publicLookup()
                        .findVirtual(
                                legacyApi,
                                "transformClassBytes",
                                MethodType.methodType(byte[].class, String.class, String.class, byte[].class))
                        .asType(INVOKE);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Cannot invoke transformer " + type.getName(), e);
            }
        }
    };

    private static final ClassValue<CompletableFuture<Node>> NODES = new ClassValue<>() {
        @Override
        protected CompletableFuture<Node> computeValue(Class<?> type) {
            MethodHandle invoke = INVOKERS.get(type);
            Field delegate = null;
            Class<?> subject = type;
            if (type.getName().startsWith("$wrapper.")) {
                try {
                    delegate = field(type.getSuperclass(), "parent");
                    subject = Class.forName(type.getName().substring(9), false, type.getClassLoader());
                } catch (ReflectiveOperationException | LinkageError e) {
                    return live(type, invoke, e);
                }
            }
            String logicalName = subject.getName();
            if (TurboConfig.isLiveTransformer(type.getName(), logicalName)) {
                return live(type, invoke, "user liveTransformers");
            }
            boolean replay = logicalName.endsWith("AccessTransformer")
                    || logicalName.endsWith("DeobfuscationTransformer")
                    || logicalName.equals(FOAMFIX)
                    || logicalName.equals(FOAMFIX_AT);
            try {
                String expected = PURE.get(logicalName);
                boolean guarded = GUARDED.containsKey(logicalName);
                if (expected == null && !guarded && !TurboConfig.isSpeculativeTransformsEnabled()) {
                    return live(type, invoke, "not audited");
                }
                if (guarded && !GUARDED.get(logicalName).equals(resourceHash(subject))) {
                    return live(type, invoke, "guard mismatch");
                }
                if (logicalName.equals(FORGE + "ModAccessTransformer")
                        && !GUARDED.get(FORGE + "AccessTransformer").equals(resourceHash(subject.getSuperclass()))) {
                    return live(type, invoke, "AT mismatch");
                }
                var implementation = PersistentTransformCache.classSourceHash(subject);
                CompletableFuture<String> environment = CompletableFuture.completedFuture("");
                MethodHandle rules = null;
                Context context = null;
                if (expected != null
                        && expected.equals(resourceHash(subject))
                        && (!subject.getSuperclass().getName().equals(FORGE + "FieldRedirectTransformer")
                                || resourceHash(subject.getSuperclass())
                                        .equals("870b5d635fda6b9ed3b9187fa50f3f3e40aa2e865a9b3e58fd60a48b46cbeda0"))) {
                    environment = PersistentTransformCache.environment(subject);
                    if (logicalName.endsWith("SideTransformer")) {
                        var lookup = MethodHandles.lookup();
                        MethodHandle debug = lookup.unreflectGetter(field(subject, "DEBUG"))
                                .asType(MethodType.methodType(boolean.class));
                        MethodHandle side = lookup.unreflectGetter(field(subject, "SIDE"))
                                .asType(MethodType.methodType(String.class));
                        context = transformer ->
                                (boolean) debug.invokeExact() ? null : String.valueOf((String) side.invokeExact());
                    } else {
                        String ruleMethod = logicalName.endsWith("MarkerTransformer")
                                        || subject.getSuperclass().getName().equals(FORGE + "FieldRedirectTransformer")
                                ? "ct$pureRuleStates"
                                : null;
                        if (ruleMethod != null) {
                            rules = ruleMethod(subject, ruleMethod);
                            if (rules == null) {
                                return live(type, invoke, "missing rules");
                            }
                        }
                    }
                    if (logicalName.equals(COLOR)) {
                        MethodHandle debug = MethodHandles.lookup()
                                .unreflectGetter(field(
                                        Class.forName(
                                                "com.isgk.colorblock.core.ColorBlockCore",
                                                false,
                                                type.getClassLoader()),
                                        "debug"))
                                .asType(MethodType.methodType(boolean.class));
                        context = transformer -> (boolean) debug.invokeExact() ? null : "false";
                    } else if (logicalName.equals(ANGELICA)) {
                        ClassLoader loader = type.getClassLoader();
                        Class<?> core =
                                Class.forName("com.gtnewhorizons.angelica.glsm.redirect.GLSMRedirector", false, loader);
                        if (!resourceHash(core)
                                .equals("5bef8e212a18254bc9dafe9c13bdbdd4ad5e8cb2371ed9cca933b08d9c6b3fa7")) {
                            return live(type, invoke, "redirector mismatch");
                        } else {
                            Class<?> parser = Class.forName(
                                    "com.gtnewhorizon.gtnhlib.asm.ClassConstantPoolParser", false, loader);
                            String parserHash = resourceHash(parser);
                            if (parserHash.isEmpty()) {
                                return live(type, invoke, "missing parser");
                            }
                            environment = environment.thenApply(hash -> hash.isEmpty() ? "" : hash + '/' + parserHash);
                            var lookup = MethodHandles.lookup();
                            MethodHandle debug = lookup.unreflectGetter(field(subject, "DEBUG"))
                                    .asType(MethodType.methodType(boolean.class));
                            MethodHandle spam = lookup.unreflectGetter(field(core, "LOG_SPAM"))
                                    .asType(MethodType.methodType(boolean.class));
                            MethodHandle assertion = lookup.unreflectGetter(field(core, "ASSERT_MAIN_THREAD"))
                                    .asType(MethodType.methodType(boolean.class));
                            MethodHandle exclusions = lookup.unreflectGetter(field(subject, "exclusions"))
                                    .asType(MethodType.methodType(String[].class, Object.class));
                            MethodHandle dump = lookup.unreflectGetter(field(
                                            Class.forName(
                                                    "com.gtnewhorizons.angelica.loading.shared.AngelicaClassDump",
                                                    true,
                                                    loader),
                                            "DUMP_CLASS"))
                                    .asType(MethodType.methodType(boolean.class));
                            Method detMethod = Class.forName(
                                            "com.gtnewhorizons.angelica.glsm.redirect.RedirectorDebugOptions",
                                            false,
                                            loader)
                                    .getMethod("enableDebug");
                            detMethod.setAccessible(true);
                            MethodHandle detection =
                                    lookup.unreflect(detMethod).asType(MethodType.methodType(boolean.class));
                            context = new Context() {
                                private volatile String[] cachedExcl;
                                private volatile boolean cachedAssert;
                                private volatile String cachedValue;

                                @Override
                                public String read(Object transformer) throws Throwable {
                                    if ((boolean) debug.invokeExact()
                                            || (boolean) spam.invokeExact()
                                            || (boolean) dump.invokeExact()
                                            || (boolean) detection.invokeExact()) {
                                        return null;
                                    }
                                    boolean a = (boolean) assertion.invokeExact();
                                    String[] excl = (String[]) exclusions.invokeExact(transformer);
                                    String v = cachedValue;
                                    if (v != null && excl == cachedExcl && a == cachedAssert) {
                                        return v;
                                    }
                                    v = a + "/" + Arrays.toString(excl);
                                    cachedExcl = excl;
                                    cachedAssert = a;
                                    cachedValue = v;
                                    return v;
                                }
                            };
                        }
                    }
                } else if (expected != null) {
                    return live(type, invoke, "implementation mismatch");
                }
                if (replay && (logicalName.endsWith("AccessTransformer") || logicalName.equals(FOAMFIX_AT))) {
                    rules = ruleMethod(subject, "ct$ruleStates");
                    if (rules == null) {
                        return live(type, invoke, "missing AT rules");
                    }
                }
                if (replay && logicalName.equals(FORGE + "DeobfuscationTransformer") && context == null) {
                    context = transformer -> {
                        String fp = DeobfRuntimeHelper.mappingFingerprint();
                        return fp.isEmpty() ? null : "deobf:" + fp;
                    };
                }
                MethodHandle ruleReader = rules;
                Context reader = context;
                Field parent = delegate;
                return implementation.thenCombine(environment, (digest, env) -> {
                    boolean eligible = digest != null && (expected == null || !env.isEmpty());
                    nodeStatus.put(
                            type.getName(),
                            "subject=" + logicalName + ", segment=" + !env.isEmpty() + ", stable=" + eligible
                                    + ", replay=" + replay);
                    return new Node(
                            invoke,
                            digest,
                            eligible ? env : "",
                            ruleReader,
                            reader,
                            parent,
                            logicalName,
                            eligible,
                            replay,
                            expected != null);
                });
            } catch (Exception | LinkageError e) {
                return live(type, invoke, e);
            }
        }
    };

    private TransformChainCache() {}

    private static MethodHandle ruleMethod(Class<?> owner, String name) {
        while (owner != null) {
            try {
                Method method = owner.getDeclaredMethod(name, String.class);
                method.setAccessible(true);
                return MethodHandles.lookup().unreflect(method).asType(RULES_MT);
            } catch (NoSuchMethodException e) {
                owner = owner.getSuperclass();
            } catch (IllegalAccessException e) {
                return null;
            }
        }
        return null;
    }

    private static CompletableFuture<Node> live(Class<?> type, MethodHandle invoke, Object reason) {
        nodeStatus.put(type.getName(), "live: " + reason);
        if (TurboConfig.isDebug()) {
            TurboConfig.debugLog("Live transform boundary: " + type.getName() + " (" + reason + ")");
        }
        return CompletableFuture.completedFuture(
                new Node(invoke, "opaque", "", null, null, null, type.getName(), false, false, false));
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static String resourceHash(Class<?> type) {
        try (InputStream in = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            return in == null ? "" : Sha256.of(in.readAllBytes());
        } catch (IOException e) {
            return "";
        }
    }

    private static Pipeline pipeline(List<?> list) {
        Pending old = previous;
        if (matchesPending(old, list)) {
            return old.ready.getNow(null);
        }
        buildingPipeline.set(true);
        try {
            Object[] instances = list.toArray();
            var metadata = new ArrayList<CompletableFuture<Node>>(instances.length);
            for (Object instance : instances) {
                metadata.add(NODES.get(instance.getClass()));
            }
            var ready = CompletableFuture.allOf(metadata.toArray(CompletableFuture[]::new))
                    .thenCombine(
                            RuntimeDiskCaches.agentHash(),
                            (ignored, hash) ->
                                    hash == null ? null : assemble(list, instances, metadata, hash, "chain-v4"));
            if (RuntimeDiskCaches.chains() != null) {
                previous = new Pending(list, instances, ready);
            }
            return ready.getNow(null);
        } finally {
            buildingPipeline.remove();
        }
    }

    private static boolean matchesPending(Pending old, List<?> list) {
        if (old == null || old.source != list || old.instances.length != list.size()) {
            return false;
        }
        int i = 0;
        for (Object instance : list) {
            if (old.instances[i++] != instance) {
                return false;
            }
        }
        return true;
    }

    private static Pipeline assemble(
            List<?> list, Object[] instances, List<CompletableFuture<Node>> metadata, String agent, String prefix) {
        Object[] subjects = new Object[instances.length];
        Node[] nodes = new Node[instances.length];
        StringBuilder identity = new StringBuilder(prefix)
                .append('/')
                .append(Runtime.version())
                .append('/')
                .append(agent)
                .append('/')
                .append(TurboConfig.isSpeculativeTransformsEnabled());
        for (int i = 0; i < instances.length; i++) {
            nodes[i] = metadata.get(i).getNow(null);
            try {
                subjects[i] = nodes[i].delegate == null ? instances[i] : nodes[i].delegate.get(instances[i]);
            } catch (IllegalAccessException e) {
                return null;
            }
            if (subjects[i] == null || !subjects[i].getClass().getName().equals(nodes[i].logicalName)) {
                return null;
            }
            if (nodes[i].legacyDirect) {
                identity.append("/legacy");
            }
            identity.append('/')
                    .append(instances[i].getClass().getName())
                    .append('/')
                    .append(nodes[i].implementation)
                    .append('/')
                    .append(nodes[i].environment);
        }
        return new Pipeline(
                list, instances, subjects, nodes, Sha256.of(identity.toString().getBytes(StandardCharsets.UTF_8)));
    }

    static void awaitPipeline(List<?> transformers) throws Exception {
        pipeline(transformers);
        previous.ready.get(30, TimeUnit.SECONDS);
    }

    static void awaitDelegatedPipeline(List<?> delegatedTransformers) throws Exception {
        delegatedPipeline(delegatedTransformers, delegatedTransformers.toArray());
        if (previousDelegated != null) {
            previousDelegated.ready.get(30, TimeUnit.SECONDS);
        }
    }

    private static Object[] unwrapDelegated(Object[] handles) {
        Object[] unwrapped = new Object[handles.length];
        for (int i = 0; i < handles.length; i++) {
            Object h = handles[i];
            if (h == null) {
                continue;
            }
            MethodHandle getter = LEGACY_UNWRAPPERS.get(h.getClass());
            if (getter != null) {
                try {
                    Object inner = getter.invokeExact(h);
                    unwrapped[i] = inner != null ? inner : h;
                } catch (Throwable ignored) {
                    unwrapped[i] = h;
                }
            } else {
                unwrapped[i] = h;
            }
        }
        return unwrapped;
    }

    private static Pipeline delegatedPipeline(List<?> sourceList, Object[] handles) {
        Pending old = previousDelegated;
        if (matchesPending(old, sourceList)) {
            return old.ready.getNow(null);
        }
        buildingPipeline.set(true);
        try {
            Object[] unwrapped = unwrapDelegated(handles);
            var metadata = new ArrayList<CompletableFuture<Node>>(unwrapped.length);
            for (int i = 0; i < unwrapped.length; i++) {
                Object instance = unwrapped[i];
                if (instance == null) {
                    return null;
                }
                Class<?> type = instance.getClass();
                CompletableFuture<Node> nodeFuture = NODES.get(type);
                // Only an unwrapped LegacyTransformerHandle delegates to IClassTransformer.transform.
                if (handles[i] == instance) {
                    MethodHandle legacyInvoke = LEGACY_INVOKERS.get(type);
                    nodeFuture = nodeFuture.thenApply(n -> n.withDelegatedInvoke(legacyInvoke));
                }
                metadata.add(nodeFuture);
            }
            var ready = CompletableFuture.allOf(metadata.toArray(CompletableFuture[]::new))
                    .thenCombine(
                            RuntimeDiskCaches.agentHash(),
                            (ignored, hash) -> hash == null
                                    ? null
                                    : assemble(sourceList, unwrapped, metadata, hash, "delegated-v2"));
            if (RuntimeDiskCaches.chains() != null) {
                previousDelegated = new Pending(sourceList, handles, ready);
            }
            return ready.getNow(null);
        } finally {
            buildingPipeline.remove();
        }
    }

    private static void clearDelegatedLock(Object lock) throws Throwable {
        if (lock == null) {
            return;
        }
        MethodHandle clear = LOCK_CLEAR.get(lock.getClass());
        if (clear != null) {
            clear.invokeExact(lock);
        }
    }

    private static boolean checkAndHandleReentrant(DelegatedLock delegated, int index) throws Throwable {
        if (delegated == null || delegated.lock == null) {
            return false;
        }
        MethodHandle isSet = LOCK_IS_SET.get(delegated.lock.getClass());
        if (isSet == null || !(boolean) isSet.invokeExact(delegated.lock)) {
            return false;
        }
        delegated.reentrant[0] = true;
        Object handle = index >= 0 && index < delegated.handles.length ? delegated.handles[index] : null;
        if (handle != null && delegated.provider != null) {
            MethodHandle getName = LEGACY_GET_NAME.get(handle.getClass());
            MethodHandle addExcl = ADD_EXCLUSION.get(delegated.provider.getClass());
            if (getName != null && addExcl != null) {
                String excludedName = (String) getName.invokeExact(handle);
                addExcl.invokeExact(delegated.provider, excludedName);
            }
        }
        clearDelegatedLock(delegated.lock);
        return true;
    }

    public static byte[] runDelegatedLegacy(
            List<?> delegatedTransformers,
            Object lock,
            Object transformerProvider,
            String name,
            String target,
            byte[] bytes)
            throws Throwable {
        if (bytes == null || delegatedTransformers == null || delegatedTransformers.isEmpty()) {
            return bytes;
        }
        Object[] handles = delegatedTransformers.toArray();
        if (handles.length == 0) {
            return bytes;
        }
        PersistentByteCache cache = RuntimeDiskCaches.chains();
        Pipeline pipeline = null;
        if (cache != null && !buildingPipeline.get()) {
            pipeline = delegatedPipeline(delegatedTransformers, handles);
        }
        DelegatedLock delegated = new DelegatedLock(lock, transformerProvider, handles, new boolean[1]);
        if (pipeline == null) {
            if (cache != null) {
                CompleteTransformCache.recordBypass();
            }
            for (int i = 0; i < handles.length; i++) {
                Object transformer = handles[i];
                clearDelegatedLock(lock);
                bytes = (byte[]) LEGACY_INVOKERS.get(transformer.getClass()).invokeExact(transformer, name, target, bytes);
                checkAndHandleReentrant(delegated, i);
            }
            return bytes;
        }
        clearDelegatedLock(lock);
        return runPipeline(pipeline, cache, name, target, bytes, delegated);
    }

    public static byte[] run(List<?> transformers, String name, String target, byte[] bytes) throws Throwable {
        PersistentByteCache cache = RuntimeDiskCaches.chains();
        Pipeline pipeline = cache == null || buildingPipeline.get() ? null : pipeline(transformers);
        if (pipeline == null) {
            if (cache != null) {
                CompleteTransformCache.recordBypass();
            }
            for (Object transformer : transformers) {
                bytes = (byte[]) INVOKERS.get(transformer.getClass()).invokeExact(transformer, name, target, bytes);
            }
            return bytes;
        }
        return runPipeline(pipeline, cache, name, target, bytes, null);
    }

    private static byte[] runPipeline(
            Pipeline pipeline,
            PersistentByteCache cache,
            String name,
            String target,
            byte[] bytes,
            DelegatedLock delegated)
            throws Throwable {
        calls.increment();
        boolean cached = false;
        int live = 0;
        for (int start = 0; start < pipeline.nodes.length; ) {
            Region region = pipeline.plan.regions[start];
            if (region == null) {
                bytes = invoke(pipeline, start++, name, target, bytes, null, delegated);
                live++;
                continue;
            }
            var complete = CompleteTransformCache.prepare(pipeline, region, name, target, bytes);
            if (complete != null && complete.hit()) {
                hits.increment();
                if (complete.unchanged()) {
                    unchangedHits.increment();
                }
                skippedNodes.add(region.end - start - complete.replayCount());
                bytes = complete.restore(name, target, bytes, delegated);
                cached = true;
                start = region.end;
                continue;
            }
            if (complete == null && region.preMixin != null && bytes != null) {
                var preComplete =
                        CompleteTransformCache.preparePreMixin(pipeline, region.preMixin, name, target, bytes);
                if (preComplete != null && preComplete.hit()) {
                    hits.increment();
                    if (preComplete.unchanged()) {
                        unchangedHits.increment();
                    }
                    skippedNodes.add(region.preMixin.end - region.preMixin.start - preComplete.replayCount());
                    bytes = preComplete.restore(name, target, bytes, delegated);
                    cached = true;
                    RunResult tail = runRegionFallback(
                            pipeline, cache, region, region.preMixin.end, region.end, null, name, target, bytes, delegated);
                    bytes = tail.bytes;
                    live += tail.live;
                    cached |= tail.cached;
                    start = region.end;
                    continue;
                }
                if (preComplete != null) {
                    RunResult head = runRegionFallback(
                            pipeline,
                            cache,
                            region.preMixin,
                            region.preMixin.start,
                            region.preMixin.end,
                            preComplete,
                            name,
                            target,
                            bytes,
                            delegated);
                    bytes = head.bytes;
                    live += head.live;
                    cached |= head.cached;
                    RunResult tail = runRegionFallback(
                            pipeline, cache, region, region.preMixin.end, region.end, null, name, target, bytes, delegated);
                    bytes = tail.bytes;
                    live += tail.live;
                    cached |= tail.cached;
                    start = region.end;
                    continue;
                }
            }
            RunResult r = runRegionFallback(
                    pipeline, cache, region, region.start, region.end, complete, name, target, bytes, delegated);
            bytes = r.bytes;
            live += r.live;
            cached |= r.cached;
            start = region.end;
        }
        if (live != 0) {
            liveNodes.add(live);
        }
        if (cached) {
            cachedCalls.increment();
        }
        return bytes;
    }

    private record RunResult(byte[] bytes, int live, boolean cached) {}

    private static RunResult runRegionFallback(
            Pipeline pipeline,
            PersistentByteCache cache,
            Region region,
            int rangeStart,
            int rangeEnd,
            CompleteTransformCache.Candidate complete,
            String name,
            String target,
            byte[] bytes,
            DelegatedLock delegated)
            throws Throwable {
        int start = rangeStart;
        int live = 0;
        boolean cached = false;
        CompleteTransformCache.PendingDeobf pendingDeobf = null;
        while (start < rangeEnd) {
            int end = Math.min(pipeline.plan.ends[start], rangeEnd);
            // Mixin targets bypassed CompleteTransformCache and receive per-launch synthetic handler IDs;
            // caching pure segments strictly after active Mixin never hits across launches and appends ~4 MiB/launch.
            boolean postMixinVolatile = complete == null && region.mixins.length > 0 && start > region.mixins[0];
            if (end <= start
                    || postMixinVolatile
                    || (pipeline.nodes.length > 1 && end - start == 1 && pipeline.nodes[start].isTrivialFastForge())) {
                Node node = pipeline.nodes[start];
                if (node.isFastDeobf() && bytes != null && DeobfRuntimeHelper.canFastReplayDeobf()) {
                    var deobfHit = CompleteTransformCache.tryRestoreDeobf(pipeline, start, name, target, bytes);
                    if (deobfHit != null) {
                        if (complete != null) {
                            complete.recordDeobf(
                                    deobfHit.replay().merged(),
                                    deobfHit.replay().internalName(),
                                    deobfHit.replay().superName(),
                                    deobfHit.replay().interfaces());
                        }
                        bytes = deobfHit.bytes();
                        hits.increment();
                        skippedNodes.increment();
                        cached = true;
                        start++;
                        continue;
                    }
                    byte[] deobfInput = bytes;
                    long inHi = FastHash.hashHi(deobfInput);
                    long inLo = FastHash.hashLo(deobfInput);
                    int inLen = deobfInput.length;
                    DeobfRuntimeHelper.DeobfTrace prevTrace = DeobfRuntimeHelper.beginDeobfTrace();
                    byte[] out;
                    DeobfRuntimeHelper.DeobfTrace trace;
                    try {
                        out = invokeWithExternalDeobfTrace(
                                pipeline, start, name, target, deobfInput, complete, delegated);
                    } finally {
                        trace = DeobfRuntimeHelper.endDeobfTrace(prevTrace);
                    }
                    if (trace != null && trace.internalName != null && !trace.internalName.isEmpty()) {
                        if (complete != null) {
                            complete.recordDeobf(trace.merged, trace.internalName, trace.superName, trace.interfaces);
                        }
                        if (out != null && out != deobfInput && (delegated == null || !delegated.reentrant[0])) {
                            String mappingFp = DeobfRuntimeHelper.mappingFingerprint();
                            if (mappingFp != null && !mappingFp.isEmpty()) {
                                byte[] storedOut = Arrays.equals(deobfInput, out) ? null : out.clone();
                                pendingDeobf = new CompleteTransformCache.PendingDeobf(
                                        start,
                                        mappingFp,
                                        inHi,
                                        inLo,
                                        inLen,
                                        storedOut,
                                        trace.merged,
                                        trace.internalName,
                                        trace.superName,
                                        trace.interfaces);
                            }
                        }
                    }
                    bytes = out;
                    live++;
                    start++;
                    continue;
                }
                bytes = invoke(pipeline, start++, name, target, bytes, complete, delegated);
                live++;
                continue;
            }
            var initial = start == region.start ? complete : null;
            String key =
                    bytes == null || !cache.isReady() ? null : key(pipeline, start, end, name, target, bytes, initial);
            byte[] saved = key == null ? null : cache.getShared(key);
            if (saved != null && saved.length > 0 && saved[0] >= 0 && saved[0] <= 2) {
                hits.increment();
                cached = true;
                skippedNodes.add(end - start);
                if (saved[0] == 0) {
                    unchangedHits.increment();
                } else {
                    bytes = saved[0] == 2 ? null : Arrays.copyOfRange(saved, 1, saved.length);
                }
            } else {
                byte[] before = key == null ? null : initial == null ? bytes.clone() : initial.original();
                if (key != null) {
                    misses.increment();
                }
                boolean reentrantBefore = delegated != null && delegated.reentrant[0];
                for (int i = start; i < end; i++) {
                    bytes = invoke(pipeline, i, name, target, bytes, complete, delegated);
                }
                live += end - start;
                if (key != null && (delegated == null || (!reentrantBefore && !delegated.reentrant[0]))) {
                    cache.putOwned(key, segmentResult(before, bytes));
                    stores.increment();
                }
            }
            start = end;
        }
        boolean canStore = delegated == null || !delegated.reentrant[0];
        boolean completeStored = canStore && complete != null && complete.store(bytes);
        if (canStore && !completeStored && pendingDeobf != null) {
            CompleteTransformCache.storeDeobf(pipeline, pendingDeobf, name, target);
        }
        return new RunResult(bytes, live, cached);
    }

    private static byte[] invokeTransformer(
            Pipeline pipeline, int index, String name, String target, byte[] bytes, DelegatedLock delegated)
            throws Throwable {
        if (delegated != null) {
            clearDelegatedLock(delegated.lock);
        }
        byte[] result = (byte[]) pipeline.nodes[index].invoke.invokeExact(pipeline.instances[index], name, target, bytes);
        if (delegated != null) {
            checkAndHandleReentrant(delegated, index);
        }
        return result;
    }

    private static byte[] invokeWithExternalDeobfTrace(
            Pipeline pipeline,
            int index,
            String name,
            String target,
            byte[] bytes,
            CompleteTransformCache.Candidate complete,
            DelegatedLock delegated)
            throws Throwable {
        long before = complete == null ? 0 : complete.before(index, name, target, bytes);
        byte[] result = invokeTransformer(pipeline, index, name, target, bytes, delegated);
        if (complete != null) {
            complete.after(index, before, result);
        }
        return result;
    }

    private static byte[] segmentResult(byte[] before, byte[] bytes) {
        if (bytes == null) {
            return new byte[] {2};
        }
        if (Arrays.equals(before, bytes)) {
            return new byte[] {0};
        }
        byte[] result = new byte[bytes.length + 1];
        result[0] = 1;
        System.arraycopy(bytes, 0, result, 1, bytes.length);
        return result;
    }

    private static byte[] invoke(
            Pipeline pipeline,
            int index,
            String name,
            String target,
            byte[] bytes,
            CompleteTransformCache.Candidate complete,
            DelegatedLock delegated)
            throws Throwable {
        Node node = pipeline.nodes[index];
        long before = complete == null ? 0 : complete.before(index, name, target, bytes);
        boolean traceDeobf = complete != null && node.isFastDeobf() && DeobfRuntimeHelper.canFastReplayDeobf();
        DeobfRuntimeHelper.DeobfTrace prevTrace = traceDeobf ? DeobfRuntimeHelper.beginDeobfTrace() : null;
        byte[] result;
        try {
            result = invokeTransformer(pipeline, index, name, target, bytes, delegated);
        } finally {
            if (traceDeobf) {
                DeobfRuntimeHelper.DeobfTrace trace = DeobfRuntimeHelper.endDeobfTrace(prevTrace);
                if (trace != null && trace.internalName != null) {
                    complete.recordDeobf(trace.merged, trace.internalName, trace.superName, trace.interfaces);
                }
            }
        }
        if (complete != null) {
            complete.after(index, before, result);
        }
        return result;
    }

    static void replay(Pipeline pipeline, int index, String name, String target, byte[] bytes) throws Throwable {
        replay(pipeline, index, name, target, bytes, null);
    }

    static void replay(Pipeline pipeline, int index, String name, String target, byte[] bytes, DelegatedLock delegated)
            throws Throwable {
        liveNodes.increment();
        Node node = pipeline.nodes[index];
        if (!node.readOnlyReplay()) {
            bytes = bytes.clone();
        }
        boolean deobf = node.logicalName.equals(FORGE + "DeobfuscationTransformer");
        byte[] previousRaw = deobf ? DeobfRuntimeHelper.enterTransform(bytes) : null;
        try {
            invokeTransformer(pipeline, index, name, target, bytes, delegated);
        } finally {
            if (deobf) {
                DeobfRuntimeHelper.exitTransform(previousRaw);
            }
        }
    }

    private static String key(
            Pipeline pipeline,
            int start,
            int end,
            String name,
            String target,
            byte[] bytes,
            CompleteTransformCache.Candidate initial) {
        try {
            var data = new ByteArrayOutputStream(128);
            var out = new DataOutputStream(data);
            PersistentTransformCache.writeString(out, name);
            PersistentTransformCache.writeString(out, target);
            out.writeUTF(initial == null ? FastHash.hex128(bytes) : initial.hash());
            for (int i = start; i < end; i++) {
                Context context = pipeline.nodes[i].context;
                if (context != null) {
                    String current = context.read(pipeline.subjects[i]);
                    if (current == null) {
                        return null;
                    }
                    out.writeInt(i);
                    out.writeUTF(current);
                }
                MethodHandle method = pipeline.nodes[i].rules;
                if (method == null) {
                    continue;
                }
                var rules = pipeline.nodes[i].readRules(pipeline.subjects[i], name, target);
                if (rules == null) {
                    return null;
                } // Side 的 DEBUG 模式需要执行日志。
                out.writeInt(i);
                out.writeInt(rules.length);
                for (var rule : rules) {
                    PersistentTransformCache.writeRule(out, rule, false);
                }
            }
            return pipeline.signature + '/' + start + '-' + end + '/' + Sha256.of(data.toByteArray());
        } catch (Throwable e) {
            if (e instanceof Error err) {
                throw err;
            }
            return null;
        }
    }

    public static Stats stats() {
        return new Stats(
                hits.sum(),
                unchangedHits.sum(),
                misses.sum(),
                stores.sum(),
                skippedNodes.sum(),
                liveNodes.sum(),
                calls.sum(),
                cachedCalls.sum());
    }

    public static void release() {
        previous = null;
        previousDelegated = null;
    }
}
